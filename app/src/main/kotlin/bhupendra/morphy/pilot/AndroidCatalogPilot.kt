package bhupendra.morphy.pilot

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.content.pm.SigningInfo
import android.os.IBinder
import android.os.Looper
import android.os.RemoteException
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.suspendCancellableCoroutine
import org.morphy.host.ICatalogCallback
import org.morphy.host.ICatalogPilot

class PilotUnavailable : Exception("catalog pilot unavailable")

/**
 * Binds the explicit catalog service for the calling user.
 * The package may be a normal install or a system image. The connection callbacks
 * run on a daemon thread, and cleanup posted from the main thread does not wait.
 */
internal class AndroidPilotOpener(
    private val context: Context,
    private val executor: Executor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "catalog-pilot").apply { isDaemon = true }
    },
) : PilotOpener {
    private val component = ComponentName(HOST_PACKAGE, HOST_CLASS)

    override fun identity(): HostIdentity? {
        val packages = context.packageManager ?: return null
        val info = try {
            packages.getPackageInfo(
                HOST_PACKAGE,
                PackageManager.PackageInfoFlags.of(PackageManager.GET_SIGNING_CERTIFICATES.toLong()),
            )
        } catch (_: PackageManager.NameNotFoundException) {
            return null
        } catch (_: RuntimeException) {
            return null
        }
        val app = info.applicationInfo ?: return null
        if (info.packageName != HOST_PACKAGE) return null
        val service = try {
            packages.getServiceInfo(component, PackageManager.ComponentInfoFlags.of(0))
        } catch (_: PackageManager.NameNotFoundException) {
            null
        } catch (_: RuntimeException) {
            null
        }
        val instant = try {
            packages.isInstantApp(HOST_PACKAGE)
        } catch (_: RuntimeException) {
            true
        }
        return identifyHost(
            HostPackageFacts(
                enabled = app.enabled,
                flags = app.flags,
                sharedUserId = info.sharedUserId,
                servicePresent = service != null && service.packageName == HOST_PACKAGE,
                serviceExported = service?.exported == true,
                serviceEnabled = service?.enabled == true,
                instant = instant,
                signerSha256 = currentSignerSha256(info.signingInfo),
            ),
        )
    }

    override suspend fun open(): PilotSession = suspendCancellableCoroutine { cont ->
        val settled = AtomicBoolean(false)
        val holder = AtomicReference<AndroidPilotSession?>(null)
        lateinit var connection: ServiceConnection
        connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
                val pilot = service?.let { ICatalogPilot.Stub.asInterface(it) }
                if (service == null || pilot == null) {
                    if (settled.compareAndSet(false, true)) cont.resumeWithException(PilotUnavailable())
                    unbind(connection)
                    return
                }
                val session = AndroidPilotSession(context, connection, service, pilot, executor)
                holder.set(session)
                if (!settled.compareAndSet(false, true)) {
                    session.close()
                    return
                }
                cont.resume(session)
            }

            override fun onServiceDisconnected(name: ComponentName?) {
                holder.get()?.markDead()
            }

            override fun onBindingDied(name: ComponentName?) {
                holder.get()?.markDead()
            }

            override fun onNullBinding(name: ComponentName?) {
                if (settled.compareAndSet(false, true)) cont.resumeWithException(PilotUnavailable())
                unbind(connection)
            }
        }
        val bound = try {
            context.bindService(explicitIntent(), bindFlags(), executor, connection)
        } catch (_: RuntimeException) {
            false
        }
        if (!bound) {
            if (settled.compareAndSet(false, true)) cont.resumeWithException(PilotUnavailable())
            return@suspendCancellableCoroutine
        }
        cont.invokeOnCancellation {
            if (settled.compareAndSet(false, true)) unbind(connection)
        }
    }

    private fun explicitIntent(): Intent = Intent().setComponent(component).setPackage(HOST_PACKAGE)

    private fun bindFlags(): Int = Context.BIND_AUTO_CREATE or Context.BIND_NOT_FOREGROUND

    private fun unbind(connection: ServiceConnection) {
        executor.execute {
            try {
                context.unbindService(connection)
            } catch (_: RuntimeException) {
            }
        }
    }
}

fun currentSignerSha256(signing: SigningInfo?): String? {
    if (signing == null || signing.hasMultipleSigners()) return null
    val signers = signing.apkContentsSigners ?: return null
    if (signers.size != 1) return null
    val certificate = signers[0]?.toByteArray() ?: return null
    return sha256Hex(certificate)
}

internal fun allowlistFromManifest(context: Context): Set<String> {
    val info = try {
        context.packageManager.getApplicationInfo(
            context.packageName,
            PackageManager.ApplicationInfoFlags.of(PackageManager.GET_META_DATA.toLong()),
        )
    } catch (_: PackageManager.NameNotFoundException) {
        return emptySet()
    } catch (_: RuntimeException) {
        return emptySet()
    }
    return parseSignerAllowlist(info.metaData?.getString(HOST_SIGNER_SHA256_META))
}

private class AndroidPilotSession(
    private val context: Context,
    private val connection: ServiceConnection,
    private val binder: IBinder,
    private val pilot: ICatalogPilot,
    private val executor: Executor,
) : PilotSession {
    private val gate = Any()
    private val closed = AtomicBoolean(false)
    private val linked = AtomicBoolean(false)
    private val inactive = AtomicBoolean(false)
    private val callbackSent = AtomicBoolean(false)
    private var onDeath: (() -> Unit)? = null
    private var dead = false
    private var delivered = false
    private val recipient = IBinder.DeathRecipient { markDead() }

    override fun version(): Int {
        if (inactive.get()) throw RemoteException("catalog pilot unavailable")
        return pilot.version()
    }

    override fun lookup(
        requestId: String,
        sku: String,
        onFinished: (requestId: String, status: Int, item: String, returnBy: String) -> Unit,
    ): Int {
        if (inactive.get()) throw RemoteException("catalog pilot unavailable")
        val callback = object : ICatalogCallback.Stub() {
            override fun finished(requestId: String?, status: Int, item: String?, returnBy: String?) {
                // One callback. Cancel, death, and close seal this first, so a late row is not a result.
                if (!callbackSent.compareAndSet(false, true)) return
                if (inactive.get()) return
                onFinished(requestId.orEmpty(), status, item.orEmpty(), returnBy.orEmpty())
            }
        }
        return pilot.lookup(requestId, sku, callback)
    }

    override fun cancel(requestId: String) {
        inactive.set(true)
        dispatch {
            try {
                pilot.cancel(requestId)
            } catch (_: RemoteException) {
            }
        }
    }

    override fun linkDeath(onDeath: () -> Unit) {
        val fireNow = synchronized(gate) {
            this.onDeath = onDeath
            if (dead && !delivered) {
                delivered = true
                true
            } else {
                false
            }
        }
        if (fireNow) {
            onDeath()
            return
        }
        try {
            binder.linkToDeath(recipient, 0)
            linked.set(true)
            if (closed.get()) unlinkDeath()
        } catch (_: RemoteException) {
            markDead()
        }
    }

    private fun unlinkDeath() {
        if (!linked.compareAndSet(true, false)) return
        try {
            binder.unlinkToDeath(recipient, 0)
        } catch (_: NoSuchElementException) {
        } catch (_: RuntimeException) {
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        inactive.set(true)
        dispatch {
            unlinkDeath()
            try {
                context.unbindService(connection)
            } catch (_: RuntimeException) {
            }
        }
    }

    fun markDead() {
        inactive.set(true)
        val listener = synchronized(gate) {
            dead = true
            if (delivered) return
            delivered = onDeath != null
            if (delivered) onDeath else null
        }
        listener?.invoke()
    }

    private fun dispatch(block: () -> Unit) {
        if (onMainThread()) executor.execute(block) else block()
    }

    private fun onMainThread(): Boolean {
        val main = Looper.getMainLooper() ?: return false
        return Looper.myLooper() == main
    }
}

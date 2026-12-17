package bhupendra.morphy.pilot

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import android.os.RemoteException
import android.view.Surface
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.morphy.host.ICatalogInspection
import org.morphy.host.ICatalogInspectionCallback

/** A separate, explicitly requested view of the sample mug. Never reuse a task's permission. */
internal suspend fun inspectSample(context: Context, surface: Surface, accepted: () -> Unit): Int =
    withContext(Dispatchers.IO) {
        val app = context.applicationContext
        val opener = AndroidPilotOpener(app, app.mainExecutor)
        val approved = allowlistFromManifest(app)
        if (approved.isEmpty() || opener.identity()?.signerSha256 !in approved)
            return@withContext ICatalogInspection.DENIED
        val target = ComponentName(HOST_PACKAGE, HOST_CLASS)
        val gate = TerminalGate()
        val ended = CompletableDeferred<Int>()
        val ready = CompletableDeferred<IBinder?>()
        val id = UUID.randomUUID().toString()
        val abandoned = AtomicBoolean(false)
        fun offer(status: Int) {
            if (gate.offer(status)) ended.complete(status)
        }
        val callback = object : ICatalogInspectionCallback.Stub() {
            override fun finished(requestId: String?, status: Int) {
                if (requestId == id) offer(status)
            }
        }
        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, service: IBinder) {
                if (abandoned.get()) return
                if (name != target || !ready.complete(service)) offer(ICatalogInspection.REVOKED)
            }
            private fun lost() {
                ready.complete(null)
                offer(ICatalogInspection.REVOKED)
            }
            override fun onNullBinding(name: ComponentName) = lost()
            override fun onBindingDied(name: ComponentName) = lost()
            override fun onServiceDisconnected(name: ComponentName) = lost()
        }
        val intent = Intent("org.morphy.host.action.INSPECT").setComponent(target)
        var remote: ICatalogInspection? = null
        var death: IBinder.DeathRecipient? = null
        var binder: IBinder? = null
        try {
            if (!app.bindService(intent, connection, Context.BIND_AUTO_CREATE))
                return@withContext ICatalogInspection.UNAVAILABLE
            val bound = withTimeoutOrNull(4_000L) { ready.await() }
                ?: return@withContext ICatalogInspection.UNAVAILABLE
            binder = bound
            val recipient = IBinder.DeathRecipient { offer(ICatalogInspection.REVOKED) }
            death = recipient
            try {
                bound.linkToDeath(recipient, 0)
            } catch (_: RemoteException) {
                return@withContext ICatalogInspection.UNAVAILABLE
            }
            if (bound.interfaceDescriptor != ICatalogInspection.DESCRIPTOR ||
                opener.identity()?.signerSha256 !in approved || !surface.isValid)
                return@withContext ICatalogInspection.UNAVAILABLE
            val api = ICatalogInspection.Stub.asInterface(bound)
            if (api.version() != ICatalogInspection.VERSION) return@withContext ICatalogInspection.UNAVAILABLE
            currentCoroutineContext().ensureActive()
            remote = api
            val acceptedCall = api.inspect(id, "SKU-MUG-02", surface, callback)
            // The synchronous status is acceptance or a refusal. It is not a successful view.
            if (acceptedCall != ICatalogInspection.OK) return@withContext acceptedCall
            gate.status()?.let { return@withContext it }
            currentCoroutineContext().ensureActive()
            if (!ended.isCompleted) withContext(Dispatchers.Main.immediate) {
                currentCoroutineContext().ensureActive()
                if (gate.status() == null) accepted()
            }
            withTimeoutOrNull(31_000L) { ended.await() } ?: ICatalogInspection.TIMEOUT
        } catch (cancel: kotlinx.coroutines.CancellationException) {
            throw cancel
        } catch (_: Exception) {
            ICatalogInspection.UNAVAILABLE
        } finally {
            withContext(NonCancellable) {
                // Seal before stop so a callback from teardown cannot become a late success.
                abandoned.set(true)
                gate.seal()
                val token = death
                val bound = binder
                if (token != null && bound != null) runCatching { bound.unlinkToDeath(token, 0) }
                runCatching { remote?.stop(id) }
                runCatching { app.unbindService(connection) }
            }
        }
    }

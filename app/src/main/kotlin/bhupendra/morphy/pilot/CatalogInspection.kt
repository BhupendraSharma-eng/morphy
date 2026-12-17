package bhupendra.morphy.pilot

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import android.view.Surface
import java.util.UUID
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
        val ready = CompletableDeferred<IBinder?>()
        val ended = CompletableDeferred<Int>()
        val id = UUID.randomUUID().toString()
        val callback = object : ICatalogInspectionCallback.Stub() {
            override fun finished(requestId: String?, status: Int) {
                if (id == requestId) ended.complete(status)
            }
        }
        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, service: IBinder) {
                if (name != target || !ready.complete(service)) lost()
            }
            private fun lost() {
                ready.complete(null)
                ended.complete(ICatalogInspection.REVOKED)
            }
            override fun onNullBinding(name: ComponentName) = lost()
            override fun onBindingDied(name: ComponentName) = lost()
            override fun onServiceDisconnected(name: ComponentName) = lost()
        }
        val intent = Intent("org.morphy.host.action.INSPECT").setComponent(target)
        var remote: ICatalogInspection? = null
        try {
            if (!app.bindService(intent, connection, Context.BIND_AUTO_CREATE))
                return@withContext ICatalogInspection.UNAVAILABLE
            val binder = withTimeoutOrNull(4000L) { ready.await() }
                ?: return@withContext ICatalogInspection.UNAVAILABLE
            if (binder.interfaceDescriptor != ICatalogInspection.DESCRIPTOR ||
                opener.identity()?.signerSha256 !in approved || !surface.isValid)
                return@withContext ICatalogInspection.UNAVAILABLE
            val api = ICatalogInspection.Stub.asInterface(binder)
            if (api.version() != ICatalogInspection.VERSION) return@withContext ICatalogInspection.UNAVAILABLE
            currentCoroutineContext().ensureActive()
            remote = api
            val result = api.inspect(id, "SKU-MUG-02", surface, callback)
            if (result != ICatalogInspection.OK) return@withContext result
            if (!ended.isCompleted) withContext(Dispatchers.Main.immediate) { accepted() }
            withTimeoutOrNull(31_000L) { ended.await() } ?: ICatalogInspection.TIMEOUT
        } finally {
            withContext(NonCancellable) {
                runCatching { remote?.stop(id) }
                runCatching { app.unbindService(connection) }
            }
        }
    }

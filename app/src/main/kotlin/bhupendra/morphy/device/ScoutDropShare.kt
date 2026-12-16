package bhupendra.morphy.device

import android.app.Activity
import android.app.Application
import android.content.ClipData
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.Lifecycle
import bhupendra.morphy.core.agent.Tool
import bhupendra.morphy.core.agent.ToolOutcome
import bhupendra.morphy.core.scoutdrop.ACTION_SEND
import bhupendra.morphy.core.scoutdrop.ACTION_SEND_MULTIPLE
import bhupendra.morphy.core.scoutdrop.LaunchFailure
import bhupendra.morphy.core.scoutdrop.MAX_SHARED_FILES
import bhupendra.morphy.core.scoutdrop.PickedFile
import bhupendra.morphy.core.scoutdrop.PreparedShare
import bhupendra.morphy.core.scoutdrop.SCOUT_DROP_PACKAGE
import bhupendra.morphy.core.scoutdrop.SCOUT_DROP_SHARE_CLASS
import bhupendra.morphy.core.scoutdrop.Selection
import bhupendra.morphy.core.scoutdrop.ShareEnvironment
import bhupendra.morphy.core.scoutdrop.ShareIntentPlan
import bhupendra.morphy.core.scoutdrop.ShareResult
import bhupendra.morphy.core.scoutdrop.ShareSession
import bhupendra.morphy.core.scoutdrop.TargetProbe
import bhupendra.morphy.core.scoutdrop.ComponentMatch
import bhupendra.morphy.core.scoutdrop.intentPlan
import bhupendra.morphy.core.scoutdrop.isReviewed
import bhupendra.morphy.core.scoutdrop.scoutDropTool
import bhupendra.morphy.core.scoutdrop.surfaceFor
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.lang.ref.WeakReference
import java.util.UUID

/**
 * Opens Scout Drop's share screen for files the user just picked.
 *
 * The model cannot supply a path, URI, or peer. URIs stay in [held] and are granted only to
 * [SCOUT_DROP_SHARE_CLASS], with [Intent.FLAG_GRANT_READ_URI_PERMISSION] and clip data, until
 * [bhupendra.morphy.core.scoutdrop.GRANT_TTL_MS] after the screen opens. Opening that screen is not delivery.
 *
 * [install] registers the document picker in [Application.ActivityLifecycleCallbacks.onActivityPostCreated],
 * after the activity restores result state and before it is started. If that log line says registration
 * failed, call [attach] from the activity field initializer instead.
 */
class ScoutDropShare(private val context: android.content.Context) {
    private val session = ShareSession()
    private val main = Handler(Looper.getMainLooper())
    private val gate = Any()
    private val held = LinkedHashMap<String, Uri>()
    private val seen = mutableListOf<WeakReference<ComponentActivity>>()
    private val hosts = mutableListOf<Host>()
    private val failed = HashSet<Int>()
    private var waiter: CancellableContinuation<PickEnd>? = null
    private var pendingTimeout: Runnable? = null
    private var installed = false

    val tool: Tool = scoutDropTool { handle(it) }

    fun install(app: Application) {
        if (installed) return
        installed = true
        runCatching {
            app.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
                override fun onActivityPostCreated(activity: Activity, savedInstanceState: Bundle?) {
                    if (activity is ComponentActivity) attach(activity)
                }
                override fun onActivityDestroyed(activity: Activity) {
                    val cont = synchronized(gate) {
                        failed.remove(System.identityHashCode(activity))
                        seen.removeAll { it.get() == null || it.get() === activity }
                        hosts.removeAll { it.activity.get() == null || it.activity.get() === activity }
                        if (hosts.isEmpty()) waiter.also { waiter = null } else null
                    }
                    if (cont != null) {
                        clearTimeout()
                        complete(cont, PickEnd.Ready(Selection.Cancelled))
                    }
                }
                override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
                override fun onActivityStarted(activity: Activity) = Unit
                override fun onActivityResumed(activity: Activity) = Unit
                override fun onActivityPaused(activity: Activity) = Unit
                override fun onActivityStopped(activity: Activity) = Unit
                override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
            })
        }.onFailure {
            installed = false
            Log.w(TAG, "lifecycle registration failed: ${it.javaClass.simpleName}")
        }
    }

    /**
     * Registers the system document picker and the Scout Drop result launcher.
     * Call before the activity is started. A second call for the same instance does nothing.
     */
    fun attach(activity: ComponentActivity): Boolean {
        val id = System.identityHashCode(activity)
        synchronized(gate) {
            if (hosts.any { it.activity.get() === activity }) return true
            if (id in failed) return false
        }
        if (activity.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
            noteSeen(activity)
            Log.w(TAG, "picker registration skipped because the activity is already started")
            return false
        }
        return try {
            val registry = activity.activityResultRegistry
            val openOne = registry.register(KEY_ONE, activity, ActivityResultContracts.OpenDocument()) { uri ->
                finishPick(if (uri == null) Selection.Cancelled else files(listOf(uri)))
            }
            val openMany = registry.register(KEY_MANY, activity, ActivityResultContracts.OpenMultipleDocuments()) { uris ->
                finishPick(if (uris.isEmpty()) Selection.Cancelled else files(uris))
            }
            val share = registry.register(KEY_SHARE, activity, ActivityResultContracts.StartActivityForResult()) {
                // The share window closed. That is not delivery and not a request to send again.
            }
            synchronized(gate) {
                noteSeenLocked(activity)
                hosts.add(Host(WeakReference(activity), openOne, openMany, share))
            }
            true
        } catch (error: RuntimeException) {
            synchronized(gate) { failed.add(id) }
            noteSeen(activity)
            Log.w(TAG, "picker registration failed: ${error.javaClass.simpleName}")
            false
        }
    }

    private suspend fun handle(args: kotlinx.serialization.json.JsonObject): ToolOutcome {
        when (val step = session.start(args, environment())) {
            is ShareSession.Step.Stop -> return present(step.result)
            is ShareSession.Step.Open -> return present(session.fail(step.prepared.requestId, LaunchFailure.Rejected))
            is ShareSession.Step.Pick -> return afterPick(step, awaitPick(step))
        }
    }

    private suspend fun afterPick(pick: ShareSession.Step.Pick, end: PickEnd?): ToolOutcome {
        if (end == null) return present(session.abandon(pick.id))
        return when (end) {
            is PickEnd.Failed -> present(session.fail(pick.id, end.failure))
            is PickEnd.Ready -> when (val next = session.picked(pick.id, end.selection, environment())) {
                is ShareSession.Step.Stop -> {
                    drop(end.selection)
                    present(next.result)
                }
                is ShareSession.Step.Open -> dispatch(next.prepared)
                is ShareSession.Step.Pick -> {
                    drop(end.selection)
                    present(session.abandon(pick.id))
                }
            }
        }
    }

    private suspend fun dispatch(prepared: PreparedShare): ToolOutcome {
        if (!currentCoroutineContext().isActive) {
            releaseTokens(prepared.tokens)
            return present(session.cancelPrepared(prepared.requestId))
        }
        val plan = intentPlan(prepared)
        val files = synchronized(gate) { prepared.tokens.map { held[it] } }
        if (!plan.isReviewed() || files.any { it == null } || files.size != plan.streamCount) {
            releaseTokens(prepared.tokens)
            return present(session.fail(prepared.requestId, LaunchFailure.Rejected))
        }
        val uris = files.filterNotNull()
        if (uris.any { !it.isUserContent() }) {
            releaseTokens(prepared.tokens)
            return present(session.fail(prepared.requestId, LaunchFailure.Rejected))
        }
        val failure = withContext(NonCancellable) {
            withContext(Dispatchers.Main.immediate) { launch(plan, uris) }
        }
        if (failure != null) {
            releaseTokens(prepared.tokens)
            return present(session.fail(prepared.requestId, failure))
        }
        return withContext(NonCancellable) {
            val result = session.launched(prepared)
            if (result.opened) result.expiresAtMs?.let(::armExpiry) else releaseTokens(prepared.tokens)
            present(result)
        }
    }

    private suspend fun awaitPick(pick: ShareSession.Step.Pick): PickEnd? = withContext(Dispatchers.Main.immediate) {
        suspendCancellableCoroutine { cont ->
            val timeout = Runnable {
                synchronized(gate) { if (waiter === cont) waiter = null }
                complete(cont, PickEnd.Ready(Selection.Cancelled))
            }
            synchronized(gate) {
                waiter = cont
                pendingTimeout = timeout
            }
            main.postDelayed(timeout, PICK_WAIT_MS)
            cont.invokeOnCancellation {
                clearTimeout()
                synchronized(gate) { if (waiter === cont) waiter = null }
                session.abandon(pick.id)
            }
            val host = visibleHost()
            val launcher = if (pick.multiple) host?.openMany else host?.openOne
            if (host == null || launcher == null) {
                clearTimeout()
                synchronized(gate) { if (waiter === cont) waiter = null }
                complete(cont, PickEnd.Failed(if (host == null) LaunchFailure.Background else LaunchFailure.NotFound))
                return@suspendCancellableCoroutine
            }
            try {
                launcher.launch(arrayOf("*/*"))
            } catch (error: Exception) {
                clearTimeout()
                synchronized(gate) { if (waiter === cont) waiter = null }
                complete(cont, PickEnd.Failed(classify(error)))
            }
        }
    }

    private fun launch(plan: ShareIntentPlan, uris: List<Uri>): LaunchFailure? {
        val host = visibleHost() ?: return LaunchFailure.Background
        val intent = buildIntent(plan, uris)
        if (!intent.isExplicitShare(uris.size)) return LaunchFailure.Rejected
        return try {
            host.share.launch(intent)
            null
        } catch (error: Exception) {
            classify(error)
        }
    }

    private fun buildIntent(plan: ShareIntentPlan, uris: List<Uri>): Intent {
        val intent = Intent(plan.action)
        intent.component = ComponentName(plan.packageName, plan.className)
        intent.setPackage(plan.packageName)
        intent.addCategory(Intent.CATEGORY_DEFAULT)
        intent.type = plan.mimeType
        if (plan.grantRead) intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        if (plan.action == ACTION_SEND) intent.putExtra(Intent.EXTRA_STREAM, uris.single())
        else intent.putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(uris))
        if (plan.includeClip) {
            val clip = ClipData.newRawUri("shared", uris.first())
            uris.drop(1).forEach { clip.addItem(ClipData.Item(it)) }
            intent.clipData = clip
        }
        return intent
    }

    private fun Intent.isExplicitShare(count: Int): Boolean {
        val component = component ?: return false
        if (component.packageName != SCOUT_DROP_PACKAGE || component.className != SCOUT_DROP_SHARE_CLASS) return false
        if (`package` != SCOUT_DROP_PACKAGE) return false
        if (data != null || clipData == null || clipData?.itemCount != count) return false
        if (action != ACTION_SEND && action != ACTION_SEND_MULTIPLE) return false
        if ((flags and Intent.FLAG_GRANT_READ_URI_PERMISSION) == 0) return false
        if ((flags and Intent.FLAG_GRANT_WRITE_URI_PERMISSION) != 0) return false
        if ((flags and Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION) != 0) return false
        if ((flags and Intent.FLAG_ACTIVITY_NEW_TASK) != 0) return false
        val keys = extras?.keySet().orEmpty()
        if (keys.any { it in FORBIDDEN_EXTRAS }) return false
        if (ACTION_SEND == action && !keys.contains(Intent.EXTRA_STREAM)) return false
        return true
    }

    private fun environment(): ShareEnvironment = ShareEnvironment(
        foreground = anyVisible(),
        pickerReady = visibleHost() != null,
        probe = probe(),
    )

    private fun probe(): TargetProbe = runCatching {
        val pm = context.packageManager
        val name = ComponentName(SCOUT_DROP_PACKAGE, SCOUT_DROP_SHARE_CLASS)
        val explicitInfo = resolve(pm, name, ACTION_SEND)
        val explicit = explicitInfo?.let {
            ComponentMatch(
                packageName = it.packageName,
                className = it.name ?: "",
                exported = it.exported,
                send = true,
                sendMultiple = resolve(pm, name, ACTION_SEND_MULTIPLE)?.let { many ->
                    many.packageName == it.packageName && many.name == it.name
                } == true,
            )
        }
        val handlers = runCatching {
            pm.queryIntentActivities(
                Intent(ACTION_SEND).setPackage(SCOUT_DROP_PACKAGE).setType("*/*"),
                PackageManager.MATCH_DEFAULT_ONLY,
            ).size
        }.getOrDefault(0)
        TargetProbe(explicit, handlers)
    }.getOrDefault(TargetProbe(null, 0))

    private fun resolve(pm: PackageManager, name: ComponentName, action: String) =
        pm.resolveActivity(
            Intent(action).setComponent(name).setType("*/*").addCategory(Intent.CATEGORY_DEFAULT),
            PackageManager.MATCH_DEFAULT_ONLY,
        )?.activityInfo?.takeIf { it.packageName == name.packageName }

    private fun files(uris: List<Uri>): Selection {
        if (uris.isEmpty()) return Selection.Cancelled
        if (uris.size > MAX_SHARED_FILES) return Selection.Files(emptyList(), reportedCount = uris.size)
        val items = uris.map { uri ->
            val ok = uri.isUserContent()
            val token = UUID.randomUUID().toString()
            if (ok) synchronized(gate) { held[token] = uri }
            PickedFile(token, if (ok) "content" else "other", hasAuthority = ok)
        }
        return Selection.Files(items)
    }

    private fun finishPick(selection: Selection) {
        val cont = synchronized(gate) { waiter.also { waiter = null } }
        clearTimeout()
        if (cont == null) {
            drop(selection)
            return
        }
        complete(cont, PickEnd.Ready(selection))
    }

    private fun complete(cont: CancellableContinuation<PickEnd>, end: PickEnd) {
        if (!cont.isActive) {
            if (end is PickEnd.Ready) drop(end.selection)
            return
        }
        runCatching {
            cont.resume(end) { if (end is PickEnd.Ready) drop(end.selection) }
        }.onFailure {
            if (end is PickEnd.Ready) drop(end.selection)
        }
    }

    private fun drop(selection: Selection) {
        if (selection is Selection.Files) releaseTokens(selection.items.map { it.token })
    }

    private fun releaseTokens(tokens: List<String>) {
        val uris = synchronized(gate) { tokens.mapNotNull { held.remove(it) } }
        uris.forEach { uri ->
            runCatching { context.revokeUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
            runCatching {
                context.contentResolver.releasePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        }
    }

    private fun armExpiry(expiresAtMs: Long) {
        val delay = (expiresAtMs - System.currentTimeMillis() + 50L).coerceAtLeast(0L)
        main.postDelayed({
            releaseTokens(session.expire(System.currentTimeMillis()))
        }, delay)
    }

    private fun clearTimeout() {
        pendingTimeout?.let { main.removeCallbacks(it) }
        pendingTimeout = null
    }

    private fun present(result: ShareResult): ToolOutcome {
        Log.i(TAG, if (result.opened) "share screen opened" else "share not opened: ${result.failure}")
        return ToolOutcome(result.message, surfaceFor(result))
    }

    private fun visibleHost(): Host? = synchronized(gate) {
        hosts.firstOrNull { it.activity.get().isStarted() }
    }

    private fun anyVisible(): Boolean = synchronized(gate) {
        seen.any { it.get().isStarted() }
    }

    private fun noteSeen(activity: ComponentActivity) = synchronized(gate) { noteSeenLocked(activity) }

    private fun noteSeenLocked(activity: ComponentActivity) {
        if (seen.none { it.get() === activity }) seen.add(WeakReference(activity))
    }

    private fun classify(error: Exception): LaunchFailure = when {
        error is android.content.ActivityNotFoundException -> LaunchFailure.NotFound
        isBackgroundBlock(error) -> LaunchFailure.Background
        else -> LaunchFailure.NotFound
    }

    private fun isBackgroundBlock(error: Exception): Boolean {
        val text = error.message.orEmpty()
        return text.contains("background", ignoreCase = true) ||
            error.javaClass.simpleName.contains("Background", ignoreCase = true)
    }

    private fun ComponentActivity?.isStarted(): Boolean =
        this?.lifecycle?.currentState?.isAtLeast(Lifecycle.State.STARTED) == true

    private fun Uri.isUserContent(): Boolean =
        scheme == "content" && !authority.isNullOrBlank() && userInfo == null

    private class Host(
        val activity: WeakReference<ComponentActivity>,
        val openOne: ActivityResultLauncher<Array<String>>,
        val openMany: ActivityResultLauncher<Array<String>>,
        val share: ActivityResultLauncher<Intent>,
    )

    private sealed interface PickEnd {
        data class Ready(val selection: Selection) : PickEnd
        data class Failed(val failure: LaunchFailure) : PickEnd
    }

    private companion object {
        const val TAG = "ScoutDrop"
        const val KEY_ONE = "bhupendra.morphy.scoutdrop.one"
        const val KEY_MANY = "bhupendra.morphy.scoutdrop.many"
        const val KEY_SHARE = "bhupendra.morphy.scoutdrop.share"
        const val PICK_WAIT_MS = 5L * 60L * 1000L
        val FORBIDDEN_EXTRAS = setOf(
            "target",
            "name",
            "url",
            "peer",
            "device",
            "addr",
            "address",
            Intent.EXTRA_TEXT,
            Intent.EXTRA_EMAIL,
            Intent.EXTRA_SUBJECT,
        )
    }
}

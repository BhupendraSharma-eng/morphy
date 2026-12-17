package bhupendra.morphy.operator

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Binder
import android.os.IBinder
import bhupendra.morphy.core.operator.CapabilityReport
import bhupendra.morphy.core.operator.HostView
import bhupendra.morphy.core.operator.PROTOCOL
import bhupendra.morphy.core.operator.ReasonCode
import bhupendra.morphy.core.operator.Screen
import bhupendra.morphy.core.operator.ScreenBackend
import bhupendra.morphy.core.operator.ScreenSnapshot
import bhupendra.morphy.core.operator.Target
import bhupendra.morphy.core.operator.UiAction
import bhupendra.morphy.core.operator.UnavailableQuietHost
import bhupendra.morphy.device.AppCatalog
import kotlinx.coroutines.delay
import org.morphy.host.Action
import org.morphy.host.BeginRequest
import org.morphy.host.IMorphyHost
import org.morphy.host.Node
import org.morphy.host.NodeHandle
import org.morphy.host.SessionToken
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

internal data class QuietHostProbe(
    val view: HostView,
    val busy: Boolean = false,
)

/**
 * Client for `org.morphy.host.MorphyHostService` (Protocol 2 isolated virtual-display app sessions).
 * Verifies the mutual signing pin (`bhupendra.morphy.pilot.HOST_SIGNER_SHA256`) before binding.
 */
internal class QuietHostClient(
    private val context: Context,
    private val catalog: AppCatalog? = null,
) {
    companion object {
        const val HOST_PACKAGE = "org.morphy.host"
        const val HOST_SERVICE = "org.morphy.host.MorphyHostService"
        const val HOST_SIGNER_SHA256_META = "bhupendra.morphy.pilot.HOST_SIGNER_SHA256"
        private val executor: Executor = Executors.newSingleThreadExecutor { r ->
            Thread(r, "morphy-quiet-host").apply { isDaemon = true }
        }
    }

    fun probe(): QuietHostProbe {
        if (!verifyHostIdentity()) return QuietHostProbe(UnavailableQuietHost.view())
        val bound = bindHost(1500L) ?: return QuietHostProbe(UnavailableQuietHost.view())
        return try {
            val caps = bound.host.capabilities()
            val supported = caps != null &&
                caps.status == IMorphyHost.REASON_OK &&
                (caps.buildSupport and IMorphyHost.BIT_QUIET_DISPLAY) != 0 &&
                caps.protocolMax >= IMorphyHost.PROTOCOL_VIRTUAL_APP &&
                caps.operations.contains(IMorphyHost.OP_VIRTUAL_APP)
            val ops = if (supported) listOf("virtual_app") else emptyList()
            val view = HostView(
                CapabilityReport(
                    protocolMin = PROTOCOL,
                    protocolMax = caps?.protocolMax ?: PROTOCOL,
                    buildSupported = supported,
                    operations = ops,
                    reasonCodes = if (supported) emptyList() else listOf(ReasonCode.HOST_INCOMPATIBLE),
                ),
            )
            QuietHostProbe(view, busy = false)
        } catch (_: Exception) {
            QuietHostProbe(UnavailableQuietHost.view())
        } finally {
            bound.unbind()
        }
    }

    fun openSession(targetPackage: String, deadlineMs: Long = 120_000L): QuietHostOpenResult {
        if (!verifyHostIdentity()) {
            return QuietHostOpenResult.Failed(ReasonCode.HOST_UNAVAILABLE, "MorphyHost is not installed or not pinned.")
        }
        val bound = bindHost(2500L)
            ?: return QuietHostOpenResult.Failed(ReasonCode.HOST_UNAVAILABLE, "Could not bind to MorphyHostService.")
        val deathToken = Binder()
        val req = BeginRequest().apply {
            protocol = IMorphyHost.PROTOCOL_VIRTUAL_APP
            this.targetPackage = targetPackage
            targetVersionCode = 0L
            operation = IMorphyHost.OP_VIRTUAL_APP
            deadlineBudgetMs = deadlineMs
        }
        val began = try {
            bound.host.begin(req, deathToken)
        } catch (_: Exception) {
            bound.unbind()
            return QuietHostOpenResult.Failed(ReasonCode.HOST_UNAVAILABLE, "MorphyHost begin failed.")
        }
        if (began == null || began.status != IMorphyHost.REASON_OK || began.sessionId.isNullOrBlank()) {
            bound.unbind()
            val status = began?.status ?: IMorphyHost.REASON_DENIED
            val code = when (status) {
                IMorphyHost.REASON_BUSY -> ReasonCode.BUSY
                IMorphyHost.REASON_UNSUPPORTED -> ReasonCode.UNSUPPORTED
                IMorphyHost.REASON_NOT_FOUND -> ReasonCode.UNSUPPORTED
                else -> ReasonCode.DENIED
            }
            return QuietHostOpenResult.Failed(code, "MorphyHost refused quiet session (status=$status).")
        }
        return QuietHostOpenResult.Opened(
            QuietHostSession(
                bound = bound,
                sessionId = began.sessionId,
                displayId = began.displayId,
                deathToken = deathToken,
                catalog = catalog,
            ),
        )
    }

    private fun verifyHostIdentity(): Boolean {
        val pm = context.packageManager ?: return false
        val allowedSigners = readHostAllowlist(pm)
        if (allowedSigners.isEmpty()) return false
        val info = try {
            pm.getPackageInfo(
                HOST_PACKAGE,
                PackageManager.PackageInfoFlags.of(PackageManager.GET_SIGNING_CERTIFICATES.toLong()),
            )
        } catch (_: Exception) {
            return false
        }
        val app = info.applicationInfo ?: return false
        if (!app.enabled || info.packageName != HOST_PACKAGE || info.sharedUserId != null) return false
        val instant = try {
            pm.isInstantApp(HOST_PACKAGE)
        } catch (_: Exception) {
            true
        }
        if (instant) return false
        val service = try {
            pm.getServiceInfo(ComponentName(HOST_PACKAGE, HOST_SERVICE), PackageManager.ComponentInfoFlags.of(0))
        } catch (_: Exception) {
            return false
        }
        if (!service.exported || !service.enabled || service.packageName != HOST_PACKAGE) return false
        val signing = info.signingInfo ?: return false
        if (signing.hasMultipleSigners()) return false
        val current = signing.apkContentsSigners?.singleOrNull() ?: return false
        val sha = sha256Hex(current.toByteArray()) ?: return false
        return sha in allowedSigners
    }

    private fun readHostAllowlist(pm: PackageManager): Set<String> {
        val info = try {
            pm.getApplicationInfo(context.packageName, PackageManager.ApplicationInfoFlags.of(PackageManager.GET_META_DATA.toLong()))
        } catch (_: Exception) {
            return emptySet()
        }
        val raw = info.metaData?.getString(HOST_SIGNER_SHA256_META) ?: return emptySet()
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return emptySet()
        val parts = trimmed.split(",").map { it.trim().lowercase() }
        if (parts.any { it.length != 64 || !it.all { ch -> ch in '0'..'9' || ch in 'a'..'f' } }) {
            return emptySet()
        }
        return parts.toSet()
    }

    private fun sha256Hex(bytes: ByteArray): String? = try {
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    } catch (_: Exception) {
        null
    }

    private fun bindHost(timeoutMs: Long): BoundHost? {
        val latch = CountDownLatch(1)
        val ref = AtomicReference<IMorphyHost?>(null)
        val dead = AtomicBoolean(false)
        lateinit var conn: ServiceConnection
        conn = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
                ref.set(service?.let { IMorphyHost.Stub.asInterface(it) })
                latch.countDown()
            }

            override fun onServiceDisconnected(name: ComponentName?) {
                dead.set(true)
            }

            override fun onBindingDied(name: ComponentName?) {
                dead.set(true)
            }

            override fun onNullBinding(name: ComponentName?) {
                latch.countDown()
            }
        }
        val intent = Intent().setComponent(ComponentName(HOST_PACKAGE, HOST_SERVICE))
        val flags = Context.BIND_AUTO_CREATE or Context.BIND_NOT_FOREGROUND
        val ok = try {
            context.bindService(intent, flags, executor, conn)
        } catch (_: Exception) {
            false
        }
        if (!ok) return null
        if (!latch.await(timeoutMs, TimeUnit.MILLISECONDS) || ref.get() == null) {
            runCatching { context.unbindService(conn) }
            return null
        }
        return BoundHost(context, conn, ref.get()!!, dead)
    }
}

internal class BoundHost(
    private val context: Context,
    private val connection: ServiceConnection,
    val host: IMorphyHost,
    val dead: AtomicBoolean,
) {
    private val unbound = AtomicBoolean(false)
    fun unbind() {
        if (unbound.compareAndSet(false, true)) {
            runCatching { context.unbindService(connection) }
        }
    }
}

internal sealed interface QuietHostOpenResult {
    data class Opened(val session: QuietHostSession) : QuietHostOpenResult
    data class Failed(val code: ReasonCode, val explanation: String) : QuietHostOpenResult
}

/**
 * [Screen] implementation backed by an isolated virtual display in `MorphyHost`.
 * Strictly scoped to the session's `displayId`; never touches display 0.
 */
internal class QuietHostSession(
    private val bound: BoundHost,
    val sessionId: String,
    val displayId: Int,
    @Suppress("unused") private val deathToken: Binder,
    private val catalog: AppCatalog?,
) : Screen {
    override val backend: ScreenBackend = ScreenBackend.Quiet

    private val cancelled = AtomicBoolean(false)
    private val closed = AtomicBoolean(false)
    @Volatile var secureBlocked: Boolean = false
        private set

    private var generation: Int = 1
    private var targets: Map<Int, Target> = emptyMap()
    private var handles: Map<Int, String> = emptyMap()

    override fun isCancelled(): Boolean = cancelled.get() || bound.dead.get()

    fun stop() {
        cancelled.set(true)
        if (closed.compareAndSet(false, true)) {
            runCatching { bound.host.cancel(SessionToken().apply { id = sessionId }) }
            bound.unbind()
        }
    }

    fun close() {
        if (closed.compareAndSet(false, true)) {
            runCatching { bound.host.close(SessionToken().apply { id = sessionId }) }
            bound.unbind()
        }
    }

    override suspend fun observe(): ScreenSnapshot {
        if (isCancelled()) return ScreenSnapshot("stopped", "(stopped)")
        val res = runCatching { bound.host.observe(SessionToken().apply { id = sessionId }) }.getOrNull()
            ?: run {
                cancelled.set(true)
                return ScreenSnapshot("unavailable", "(host disconnected)")
            }
        if (res.status == IMorphyHost.REASON_SECURE_WINDOW || res.secureWindow) {
            secureBlocked = true
            stop()
            return ScreenSnapshot("secure", "(protected screen — stopped)")
        }
        if (res.status != IMorphyHost.REASON_OK) {
            cancelled.set(true)
            return ScreenSnapshot("ended", "(quiet session ended: status=${res.status})")
        }
        generation = res.generation
        val nodes = res.nodes ?: emptyArray()
        val nextTargets = LinkedHashMap<Int, Target>(nodes.size)
        val nextHandles = LinkedHashMap<Int, String>(nodes.size)
        val sb = StringBuilder()
        nodes.forEachIndexed { idx, node ->
            val id = idx + 1
            val isPwd = (node.flags and IMorphyHost.NODE_FLAG_PASSWORD) != 0
            val label = node.text?.takeIf { it.isNotBlank() } ?: node.role ?: "item"
            nextTargets[id] = Target(id, label, isPassword = isPwd)
            nextHandles[id] = node.handle ?: "n$id"
            sb.append('[').append(id).append("] ")
            if (!node.role.isNullOrBlank()) sb.append(node.role).append(' ')
            if (!node.text.isNullOrBlank()) sb.append('"').append(node.text).append('"')
            val tags = buildList {
                if ((node.flags and IMorphyHost.NODE_FLAG_CLICKABLE) != 0) add("tap")
                if ((node.flags and IMorphyHost.NODE_FLAG_EDITABLE) != 0) add("type")
                if ((node.flags and IMorphyHost.NODE_FLAG_SCROLLABLE) != 0) add("scroll")
            }
            if (tags.isNotEmpty()) sb.append(" (").append(tags.joinToString(",")).append(')')
            sb.append('\n')
        }
        targets = nextTargets
        handles = nextHandles
        val fg = res.foregroundPackage?.ifBlank { "virtual-display" } ?: "virtual-display"
        val tree = if (sb.isEmpty()) "(loading on virtual display $displayId)" else sb.toString().trimEnd()
        return ScreenSnapshot(fg, tree)
    }

    override fun target(id: Int): Target? = targets[id]

    override suspend fun act(action: UiAction): String {
        if (isCancelled()) return "stopped"
        val token = SessionToken().apply { id = sessionId }
        val reqId = UUID.randomUUID().toString()
        val (handleStr, hostAction) = when (action) {
            is UiAction.Tap -> (handles[action.id] ?: "n${action.id}") to Action().apply {
                type = IMorphyHost.ACTION_TAP
                handle = handles[action.id] ?: "n${action.id}"
            }
            is UiAction.LongPress -> (handles[action.id] ?: "n${action.id}") to Action().apply {
                type = IMorphyHost.ACTION_LONG_PRESS
                handle = handles[action.id] ?: "n${action.id}"
            }
            is UiAction.Type -> (handles[action.id] ?: "n${action.id}") to Action().apply {
                type = IMorphyHost.ACTION_TYPE
                handle = handles[action.id] ?: "n${action.id}"
                text = action.text
                enter = action.enter
            }
            is UiAction.Scroll -> (action.id?.let { handles[it] } ?: "") to Action().apply {
                type = if (action.down) IMorphyHost.ACTION_SCROLL_DOWN else IMorphyHost.ACTION_SCROLL_UP
                handle = action.id?.let { handles[it] } ?: ""
            }
            UiAction.Back -> "" to Action().apply {
                type = IMorphyHost.ACTION_BACK
                handle = ""
            }
            UiAction.Home -> return "virtual display stays isolated from home"
            is UiAction.OpenApp -> {
                val pkg = catalog?.apps?.value
                    ?.firstOrNull { it.label.equals(action.name, ignoreCase = true) || it.pkg == action.name }
                    ?.pkg ?: action.name
                "" to Action().apply {
                    type = IMorphyHost.ACTION_LAUNCH
                    handle = ""
                    text = pkg
                }
            }
        }
        val res = runCatching {
            bound.host.perform(token, generation, NodeHandle().apply { handle = handleStr }, hostAction, reqId)
        }.getOrNull() ?: run {
            cancelled.set(true)
            return "host disconnected"
        }
        if (res.status == IMorphyHost.REASON_SECURE_WINDOW) {
            secureBlocked = true
            stop()
            return "blocked: protected screen"
        }
        if (res.status != IMorphyHost.REASON_OK) {
            return "failed (status=${res.status})"
        }
        generation = res.generation
        return when (action) {
            is UiAction.Tap -> "tapped"
            is UiAction.LongPress -> "long-pressed"
            is UiAction.Type -> "typed"
            is UiAction.Scroll -> if (action.down) "scrolled down" else "scrolled up"
            UiAction.Back -> "went back"
            UiAction.Home -> "isolated"
            is UiAction.OpenApp -> "launched ${action.name}"
        }
    }

    override suspend fun settle(after: UiAction) {
        if (isCancelled()) return
        delay(if (after is UiAction.OpenApp) 900L else 350L)
    }
}

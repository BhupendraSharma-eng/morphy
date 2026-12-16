package bhupendra.morphy.core.operator

import java.util.UUID

enum class ChangeKind { Window, Focus, Task, Geometry, Content }

data class SeedNode(
    val role: String,
    val text: String,
    val actions: Set<NodeAction>,
    val password: Boolean = false,
)

/** Fired by the caller dying. Listeners run outside the watch's lock. */
class DeathWatch {
    private val listeners = mutableListOf<() -> Unit>()
    private var dead = false

    fun isDead(): Boolean = synchronized(this) { dead }

    fun listen(block: () -> Unit) {
        val fireNow = synchronized(this) {
            if (dead) true else {
                listeners += block
                false
            }
        }
        if (fireNow) block()
    }

    fun die() {
        val pending = synchronized(this) {
            if (dead) emptyList() else {
                dead = true
                listeners.toList().also { listeners.clear() }
            }
        }
        pending.forEach { it() }
    }
}

/**
 * In-memory host used as the contract oracle. One open session per device. Handles are opaque and
 * die when the window, focus, task, geometry or content changes. Cancellation fences input before
 * it is acknowledged. Request ids replay the first result.
 */
class FakeExecutionHost(
    private val operations: Map<String, Set<NodeAction>> = mapOf("lookup" to setOf(NodeAction.Read)),
    private val displayId: Int = 42,
    private val ids: () -> String = { UUID.randomUUID().toString() },
    private val handles: () -> String = { "h" + UUID.randomUUID().toString().replace("-", "").take(12) },
) {
    var nowMs: Long = 1_000L

    private val lock = Any()
    private val sessions = LinkedHashMap<String, Live>()
    private val eventLog = mutableListOf<String>()

    fun capabilities(): CapabilityReport = CapabilityReport(
        protocolMin = PROTOCOL,
        protocolMax = PROTOCOL,
        buildSupported = true,
        operations = operations.keys.toList(),
        reasonCodes = ReasonCode.entries,
    )

    fun events(): List<String> = synchronized(lock) { eventLog.toList() }

    fun appliedCount(sessionId: String): Int = synchronized(lock) { sessions[sessionId]?.applied ?: 0 }

    fun isInputFenced(sessionId: String): Boolean = synchronized(lock) {
        val live = sessions[sessionId] ?: return true
        live.inputFenced || live.phase != Phase.Open
    }

    fun begin(request: BeginRequest, death: DeathWatch): ContractResult<ExecutionSession> {
        if (death.isDead()) return ContractResult.Failed(ReasonCode.REVOKED, "caller is already dead")
        if (request.targetPackage.isBlank() || request.targetVersion.isBlank()) {
            return ContractResult.Failed(ReasonCode.DENIED, "target package and version are required")
        }
        val granted = operations[request.operation]
            ?: return ContractResult.Failed(ReasonCode.UNSUPPORTED, "operation ${request.operation} is not supported")
        if (!granted.containsAll(request.allowedActions) || request.allowedActions.isEmpty()) {
            return ContractResult.Failed(ReasonCode.DENIED, "operation ${request.operation} does not grant ${request.allowedActions}")
        }
        val created = synchronized(lock) {
            if (request.deadlineMs <= nowMs) return ContractResult.Failed(ReasonCode.EXPIRED, "deadline already passed")
            if (sessions.values.any { it.phase == Phase.Open }) {
                return ContractResult.Failed(ReasonCode.BUSY, "one quiet session is already active")
            }
            val id = ids()
            val live = Live(id, request, displayId, issued(defaultSeeds()))
            sessions[id] = live
            ContractResult.Ok(live.snapshot())
        }
        death.listen { revoke(created.value.id, "caller died") }
        if (death.isDead()) revoke(created.value.id, "caller died")
        return created
    }

    fun observe(sessionId: String): ContractResult<Observation> = synchronized(lock) {
        val live = open(sessionId) ?: return failedPhase(sessionId)
        ContractResult.Ok(
            Observation(
                sessionId = live.id,
                generation = live.generation,
                geometry = live.geometry,
                nodes = if (live.pixelOnly) emptyList() else live.nodes.map { it.redacted() },
                pixelOnly = live.pixelOnly,
            ),
        )
    }

    fun perform(call: PerformCall): ContractResult<PerformOutcome> = synchronized(lock) {
        val live = sessions[call.sessionId] ?: return ContractResult.Failed(ReasonCode.REVOKED, "no such session")
        expireIfNeeded(live)
        if (live.phase != Phase.Open && live.results[call.requestId] == null) return phaseFailure(live)
        if (call.callerUid != live.request.callerUid) return ContractResult.Failed(ReasonCode.DENIED, "caller uid does not match the session")
        if (call.androidUser != live.request.androidUser) return ContractResult.Failed(ReasonCode.DENIED, "android user does not match the session")
        if (call.packageName != live.request.targetPackage) return ContractResult.Failed(ReasonCode.DENIED, "package does not match the session")
        if (call.displayId != null && call.displayId != live.displayId) {
            return ContractResult.Failed(ReasonCode.DENIED, "refusing display ${call.displayId}")
        }
        live.results[call.requestId]?.let { return ContractResult.Ok(it.copy(replayed = true)) }
        if (live.phase != Phase.Open) return phaseFailure(live)
        if (live.inputFenced) return ContractResult.Failed(ReasonCode.CANCELLED, "input is fenced")
        if (live.pixelOnly) return ContractResult.Failed(ReasonCode.PIXEL_ONLY, "a pixel frame cannot authorize an action")
        if (call.generation != live.generation) return ContractResult.Failed(ReasonCode.STALE_OBSERVATION, "stale generation")
        val node = live.nodes.firstOrNull { it.handle == call.handle }
            ?: return ContractResult.Failed(ReasonCode.STALE_OBSERVATION, "unknown handle")
        if (live.topPackage != live.request.targetPackage) return ContractResult.Failed(ReasonCode.DENIED, "top window is ${live.topPackage}")
        if (node.password) return ContractResult.Failed(ReasonCode.DENIED, "password, PIN and OTP fields are refused")
        if (call.action !in live.request.allowedActions || call.action !in node.actions) {
            return ContractResult.Failed(ReasonCode.DENIED, "${call.action} is outside the grant")
        }
        live.applied++
        val outcome = PerformOutcome(call.action, call.handle, replayed = false)
        live.results[call.requestId] = outcome
        ContractResult.Ok(outcome)
    }

    /** Idempotent. The acknowledgement is produced only after input is fenced. */
    fun cancel(sessionId: String): CancelAck = synchronized(lock) {
        val live = sessions[sessionId] ?: return CancelAck(acknowledged = true, fenced = true, already = true)
        if (live.phase != Phase.Open) return CancelAck(acknowledged = true, fenced = live.inputFenced, already = true)
        live.inputFenced = true
        eventLog += "fence:$sessionId"
        live.phase = Phase.Cancelled
        eventLog += "ack:$sessionId"
        CancelAck(acknowledged = live.inputFenced, fenced = true, already = false)
    }

    /** Idempotent release. Also fences so a late perform cannot land. */
    fun close(sessionId: String): CancelAck = synchronized(lock) {
        val live = sessions[sessionId] ?: return CancelAck(acknowledged = true, fenced = true, already = true)
        if (live.phase != Phase.Open) return CancelAck(acknowledged = true, fenced = live.inputFenced, already = true)
        live.inputFenced = true
        eventLog += "fence:$sessionId"
        live.phase = Phase.Closed
        eventLog += "close:$sessionId"
        CancelAck(acknowledged = true, fenced = true, already = false)
    }

    /** Host process restart: every grant is gone. */
    fun restart() = synchronized(lock) {
        sessions.values.forEach {
            it.inputFenced = true
            it.phase = Phase.Revoked
        }
        sessions.clear()
        eventLog += "restart"
    }

    fun change(sessionId: String, kind: ChangeKind) {
        synchronized(lock) {
            val live = sessions[sessionId] ?: return
            bump(live, kind)
        }
    }

    fun replace(sessionId: String, seeds: List<SeedNode>, kind: ChangeKind = ChangeKind.Content) {
        synchronized(lock) {
            val live = sessions[sessionId] ?: return
            live.pendingSeeds = seeds
            bump(live, kind)
        }
    }

    fun setTopPackage(sessionId: String, packageName: String) {
        synchronized(lock) {
            val live = sessions[sessionId] ?: return
            live.topPackage = packageName
            bump(live, ChangeKind.Focus)
        }
    }

    fun setPixelOnly(sessionId: String, pixelOnly: Boolean) {
        synchronized(lock) {
            val live = sessions[sessionId] ?: return
            live.pixelOnly = pixelOnly
            bump(live, ChangeKind.Content)
        }
    }

    private fun revoke(sessionId: String, why: String) {
        synchronized(lock) {
            val live = sessions[sessionId] ?: return
            if (live.phase != Phase.Open) return
            live.inputFenced = true
            live.phase = Phase.Revoked
            eventLog += "revoke:$sessionId:$why"
        }
    }

    private fun bump(live: Live, kind: ChangeKind) {
        live.generation++
        if (kind == ChangeKind.Geometry) live.geometry = live.geometry.copy(revision = live.geometry.revision + 1)
        live.nodes = if (live.pixelOnly) emptyList() else issued(live.pendingSeeds)
    }

    private fun issued(seeds: List<SeedNode>): List<InternalNode> = seeds.map {
        InternalNode(handles(), it.role, it.text, it.actions, it.password)
    }

    private fun open(sessionId: String): Live? {
        val live = sessions[sessionId] ?: return null
        expireIfNeeded(live)
        return live.takeIf { it.phase == Phase.Open }
    }

    private fun expireIfNeeded(live: Live) {
        if (live.phase == Phase.Open && nowMs > live.request.deadlineMs) {
            live.inputFenced = true
            live.phase = Phase.Expired
        }
    }

    private fun failedPhase(sessionId: String): ContractResult<Nothing> {
        val live = sessions[sessionId] ?: return ContractResult.Failed(ReasonCode.REVOKED, "no such session")
        return phaseFailure(live)
    }

    private fun phaseFailure(live: Live): ContractResult<Nothing> = when (live.phase) {
        Phase.Open -> ContractResult.Failed(ReasonCode.DENIED, "session is not runnable")
        Phase.Cancelled -> ContractResult.Failed(ReasonCode.CANCELLED, "session was cancelled")
        Phase.Closed, Phase.Revoked -> ContractResult.Failed(ReasonCode.REVOKED, "session grant was revoked")
        Phase.Expired -> ContractResult.Failed(ReasonCode.EXPIRED, "session deadline passed")
    }

    private fun defaultSeeds() = defaultContent()

    private class Live(
        val id: String,
        val request: BeginRequest,
        val displayId: Int,
        nodesIn: List<InternalNode>,
    ) {
        var generation: Long = 1
        var geometry = DisplayGeometry(widthPx = 720, heightPx = 1280, dpi = 240, revision = 1)
        var topPackage: String = request.targetPackage
        var phase: Phase = Phase.Open
        var inputFenced: Boolean = false
        var pixelOnly: Boolean = false
        var nodes: List<InternalNode> = nodesIn
        var pendingSeeds: List<SeedNode> = defaultContent()
        var applied: Int = 0
        val results = LinkedHashMap<String, PerformOutcome>()

        fun snapshot() = ExecutionSession(
            id, request.callerUid, request.androidUser, request.targetPackage, request.targetVersion,
            request.operation, request.deadlineMs, displayId,
        )
    }

    private enum class Phase { Open, Cancelled, Closed, Expired, Revoked }

    private class InternalNode(
        val handle: String,
        val role: String,
        val text: String,
        val actions: Set<NodeAction>,
        val password: Boolean,
    ) {
        fun redacted() = ObservedNode(handle, role, redactNodeText(text, password), actions, password)
    }
}

private fun defaultContent() = listOf(
    SeedNode("Button", "Go", setOf(NodeAction.Read, NodeAction.Activate)),
    SeedNode("Text", "Order 12345678", setOf(NodeAction.Read)),
    SeedNode("Field", "1234", setOf(NodeAction.Read), password = true),
)

/**
 * Screen double of a host session. Element ids are local to the last observe(); acting on them
 * after a content change, or after cancel, does not apply the action. A repeated request id replays.
 */
class FakeScreen private constructor(
    val host: FakeExecutionHost,
    override val sessionId: String,
    private val request: BeginRequest,
) : QuietScreen {
    val appliedActions = mutableListOf<String>()
    private var generation = 0L
    private var handlesByElement = mapOf<Int, String>()
    private var observedNodes = listOf<ObservedNode>()

    override fun isCancelled(): Boolean = host.isInputFenced(sessionId)

    override suspend fun observe(): ScreenSnapshot {
        val observed = host.observe(sessionId)
        check(observed is ContractResult.Ok) { (observed as ContractResult.Failed).explanation }
        val value = observed.value
        generation = value.generation
        observedNodes = value.nodes
        handlesByElement = value.nodes.mapIndexed { index, node -> index + 1 to node.handle }.toMap()
        val tree = value.nodes.mapIndexed { index, node ->
            val flags = if (node.password) " {password}" else ""
            "[${index + 1}] ${node.role} \"${node.text}\"$flags"
        }.joinToString("\n")
        return ScreenSnapshot(request.targetPackage, tree.ifBlank { "(pixel frame only)" })
    }

    override fun target(id: Int): Target? {
        val node = observedNodes.getOrNull(id - 1) ?: return null
        return Target(id, node.text, node.password)
    }

    override suspend fun act(action: UiAction): String = act(action, "step-$generation-${action::class.simpleName}-${appliedActions.size}")

    suspend fun act(action: UiAction, requestId: String): String {
        if (host.isInputFenced(sessionId)) return "cancelled"
        val mapped = map(action) ?: return "refused: not a node action on this session"
        val (id, nodeAction) = mapped
        val handle = handlesByElement[id] ?: return "no such element"
        val result = host.perform(
            PerformCall(
                sessionId = sessionId,
                generation = generation,
                handle = handle,
                action = nodeAction,
                requestId = requestId,
                callerUid = request.callerUid,
                androidUser = request.androidUser,
                packageName = request.targetPackage,
            ),
        )
        return when (result) {
            is ContractResult.Failed -> when (result.code) {
                ReasonCode.STALE_OBSERVATION -> "stale observation"
                ReasonCode.CANCELLED -> "cancelled"
                else -> "refused: ${result.explanation}"
            }
            is ContractResult.Ok -> {
                if (!result.value.replayed) appliedActions += action.toString()
                if (result.value.replayed) "replayed" else "ok"
            }
        }
    }

    fun cancel(): CancelAck = host.cancel(sessionId)

    private fun map(action: UiAction): Pair<Int, NodeAction>? = when (action) {
        is UiAction.Tap -> action.id to NodeAction.Activate
        is UiAction.Scroll -> (action.id ?: handlesByElement.keys.firstOrNull() ?: return null) to NodeAction.Scroll
        else -> null
    }

    companion object {
        fun open(
            operation: String = "screen",
            allowed: Set<NodeAction> = setOf(NodeAction.Read, NodeAction.Activate, NodeAction.Scroll),
        ): FakeScreen {
            val host = FakeExecutionHost(operations = mapOf(operation to allowed))
            val request = BeginRequest(
                callerUid = 1,
                androidUser = 0,
                targetPackage = "example.app",
                targetVersion = "1",
                operation = operation,
                deadlineMs = host.nowMs + 60_000,
                allowedActions = allowed,
            )
            val begun = host.begin(request, DeathWatch())
            check(begun is ContractResult.Ok) { (begun as ContractResult.Failed).explanation }
            return FakeScreen(host, begun.value.id, request)
        }
    }
}

/** Quiet observations stay on this backend. The physical accessibility service does not implement it. */
interface QuietScreen : Screen {
    override val backend: ScreenBackend get() = ScreenBackend.Quiet
    val sessionId: String
}

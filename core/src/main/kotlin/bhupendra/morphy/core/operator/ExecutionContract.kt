package bhupendra.morphy.core.operator

/** Protocol spoken by a quiet host. M0 clients refuse to invent a session when no host is present. */
const val PROTOCOL = 1

enum class NodeAction { Read, Activate, Scroll }

data class CapabilityReport(
    val protocolMin: Int,
    val protocolMax: Int,
    val buildSupported: Boolean,
    val operations: List<String>,
    val reasonCodes: List<ReasonCode>,
)

data class HostView(val report: CapabilityReport) {
    val available: Boolean get() = report.buildSupported
    val compatible: Boolean get() = available && PROTOCOL in report.protocolMin..report.protocolMax && report.operations.isNotEmpty()
}

/** Honest M0 answer: nothing is installed that can open a quiet display. */
object UnavailableQuietHost {
    fun view(): HostView = HostView(
        CapabilityReport(
            protocolMin = PROTOCOL,
            protocolMax = PROTOCOL,
            buildSupported = false,
            operations = emptyList(),
            reasonCodes = listOf(ReasonCode.HOST_UNAVAILABLE),
        ),
    )
}

data class BeginRequest(
    val callerUid: Int,
    val androidUser: Int,
    val targetPackage: String,
    val targetVersion: String,
    val operation: String,
    val deadlineMs: Long,
    val allowedActions: Set<NodeAction> = setOf(NodeAction.Read),
)

data class ExecutionSession(
    val id: String,
    val callerUid: Int,
    val androidUser: Int,
    val targetPackage: String,
    val targetVersion: String,
    val operation: String,
    val deadlineMs: Long,
    val displayId: Int,
)

data class DisplayGeometry(
    val widthPx: Int,
    val heightPx: Int,
    val dpi: Int,
    val revision: Long,
    val rotation: Int = 0,
)

data class ObservedNode(
    val handle: String,
    val role: String,
    val text: String,
    val actions: Set<NodeAction>,
    val password: Boolean,
)

data class Observation(
    val sessionId: String,
    val generation: Long,
    val geometry: DisplayGeometry,
    val nodes: List<ObservedNode>,
    /** A frame with no nodes cannot authorize an action, even if a handle is guessed. */
    val pixelOnly: Boolean,
)

data class PerformCall(
    val sessionId: String,
    val generation: Long,
    val handle: String,
    val action: NodeAction,
    val requestId: String,
    val callerUid: Int,
    val androidUser: Int,
    val packageName: String,
    /** Null means the session's own display. Any other id, including 0, is rejected. */
    val displayId: Int? = null,
)

data class PerformOutcome(val action: NodeAction, val handle: String, val replayed: Boolean)

data class CancelAck(val acknowledged: Boolean, val fenced: Boolean, val already: Boolean)

sealed interface ContractResult<out T> {
    data class Ok<T>(val value: T) : ContractResult<T>
    data class Failed(val code: ReasonCode, val explanation: String) : ContractResult<Nothing>
}

private val LONG_DIGITS = Regex("\\d{4,}")

/** Password text never leaves observe(). Long digit runs keep only the last two characters. */
fun redactNodeText(text: String, password: Boolean): String = if (password) "••••" else {
    LONG_DIGITS.replace(text) { "••••" + it.value.takeLast(2) }
}

private val FORBIDDEN_PERFORM_KEYS = setOf("x", "y", "coordinate", "coordinates", "displayid", "display_id", "intent", "command")

data class ParsedPerform(val handle: String, val action: NodeAction, val requestId: String, val generation: Long)

/** Closed action vocabulary. Coordinates, display ids, intents and shell commands are refused. */
fun parseModelPerform(fields: Map<String, String>): ContractResult<ParsedPerform> {
    val forbidden = fields.keys.firstOrNull { it.lowercase() in FORBIDDEN_PERFORM_KEYS }
    if (forbidden != null) return ContractResult.Failed(ReasonCode.DENIED, "refusing $forbidden")
    val action = when (fields["action"]?.lowercase()) {
        "read" -> NodeAction.Read
        "activate" -> NodeAction.Activate
        "scroll" -> NodeAction.Scroll
        else -> return ContractResult.Failed(ReasonCode.DENIED, "unknown action")
    }
    val handle = fields["handle"] ?: return ContractResult.Failed(ReasonCode.DENIED, "handle required")
    val requestId = fields["requestId"] ?: return ContractResult.Failed(ReasonCode.DENIED, "requestId required")
    val generation = fields["generation"]?.toLongOrNull() ?: return ContractResult.Failed(ReasonCode.DENIED, "generation required")
    return ContractResult.Ok(ParsedPerform(handle, action, requestId, generation))
}

package bhupendra.morphy.core.operator

/**
 * Deterministic route choice. Models may propose a task and an attention mode; they do not get to
 * promote a failed quiet session onto the user's display.
 *
 * Order: narrowest checked structured route, then a quiet display when that route is actually
 * eligible, then visible assistance only when it was explicitly chosen. Anything else is a
 * rejection with a next step, and the physical screen stays untouched.
 */
enum class Attention { Quiet, Visible }

enum class ReasonCode {
    BUSY,
    UNSUPPORTED,
    HOST_UNAVAILABLE,
    HOST_INCOMPATIBLE,
    CONSENT_REQUIRED,
    STALE_OBSERVATION,
    EXPIRED,
    CANCELLED,
    REVOKED,
    PIXEL_ONLY,
    DENIED,
    AMBIGUOUS_DESTINATION,
}

enum class ScreenBackendNeed { None, QuietHost, VisibleAccessibility }

const val SCREEN_LEFT_ALONE = "Your screen was not taken over."

/** A shortcut or app API the caller already knows how to invoke. */
data class StructuredCandidate(
    val id: String,
    val label: String,
    val ownerPackage: String,
    /** True when following this route opens an activity on the user's display. */
    val opensVisibleActivity: Boolean,
    /** Required before a visible activity may launch. Unchecked destinations are not eligible. */
    val destinationVerified: Boolean,
    /** Lower is a narrower grant. Visible activities are wider than a direct API. */
    val grantBreadth: Int = if (opensVisibleActivity) 2 else 0,
)

data class RouteInput(
    val explicitAttention: Attention? = null,
    val structured: List<StructuredCandidate> = emptyList(),
    /** Caller already showed these structured routes and they do not finish the task. */
    val structuredDeclined: Boolean = false,
    /** App and flow have passed quiet-screen tests. */
    val quietSupported: Boolean = false,
    val quietConsent: Boolean = false,
    val hostAvailable: Boolean = false,
    val hostCompatible: Boolean = false,
    /** Another quiet session already holds the single device slot. */
    val sessionBusy: Boolean = false,
)

sealed interface RouteDecision {
    data class Structured(val chosen: StructuredCandidate, val alternatives: List<StructuredCandidate>) : RouteDecision
    data object Quiet : RouteDecision
    data object Visible : RouteDecision
    data class Rejected(val code: ReasonCode, val explanation: String, val nextAction: String) : RouteDecision
}

fun parseAttention(raw: String?): Attention? = when (raw?.trim()?.lowercase()) {
    "quiet" -> Attention.Quiet
    "visible" -> Attention.Visible
    else -> null
}

/** A declared foreign package is not our destination. A missing declaration stays with the owner. */
fun shortcutDestinationVerified(ownerPackage: String, declaredDestinationPackage: String?): Boolean =
    declaredDestinationPackage == null || declaredDestinationPackage == ownerPackage

/**
 * Quiet failure stays a rejection. Callers must not treat the result as permission to open the
 * accessibility backend.
 */
fun afterQuietFailure(code: ReasonCode, detail: String): RouteDecision.Rejected = RouteDecision.Rejected(
    code = code,
    explanation = detail.trim().ifBlank { "The quiet session did not finish." } + " " + SCREEN_LEFT_ALONE,
    nextAction = "Start a new request if you still want it. Choose Open with me only for a separate visible session. " +
        "This quiet session will not continue on your screen.",
)

fun RouteDecision.backendNeed(): ScreenBackendNeed = when (this) {
    is RouteDecision.Structured, is RouteDecision.Rejected -> ScreenBackendNeed.None
    RouteDecision.Quiet -> ScreenBackendNeed.QuietHost
    RouteDecision.Visible -> ScreenBackendNeed.VisibleAccessibility
}

fun selectRoute(input: RouteInput): RouteDecision {
    val considerStructured = input.explicitAttention != Attention.Visible && !input.structuredDeclined
    if (considerStructured) {
        val eligible = input.structured.filter { it.eligibleFor(input.explicitAttention) }
            .sortedWith(compareBy({ it.grantBreadth }, { it.id }))
        if (eligible.isNotEmpty()) return RouteDecision.Structured(eligible.first(), eligible.drop(1))
    }
    if (input.explicitAttention == Attention.Visible) return RouteDecision.Visible
    val ambiguousOnly = considerStructured &&
        input.structured.any { it.opensVisibleActivity && !it.destinationVerified } &&
        input.structured.none { it.eligibleFor(input.explicitAttention) }
    return quietDecision(input, ambiguousOnly)
}

private fun StructuredCandidate.eligibleFor(attention: Attention?): Boolean {
    if (opensVisibleActivity && !destinationVerified) return false
    // A quiet request must not open an activity just because a shortcut exists.
    if (attention == Attention.Quiet && opensVisibleActivity) return false
    return true
}

private fun quietDecision(input: RouteInput, ambiguousOnly: Boolean): RouteDecision {
    val quietCandidate = input.explicitAttention == Attention.Quiet || input.quietSupported
    if (!quietCandidate) {
        return if (ambiguousOnly) ambiguousDestination() else unsupported(input)
    }
    // From here the answer is a quiet result or a rejection. Never visible assistance.
    if (!input.hostAvailable) return unavailableHost(input)
    if (!input.hostCompatible) return incompatibleHost()
    if (!input.quietSupported) return unsupported(input)
    if (!input.quietConsent) return consentRequired()
    if (input.sessionBusy) return busy()
    return RouteDecision.Quiet
}

private fun unavailableHost(input: RouteInput) = RouteDecision.Rejected(
    code = ReasonCode.HOST_UNAVAILABLE,
    explanation = "MorphyHost is not available, so this cannot run on a quiet display." +
        (if (input.quietSupported) "" else " This flow is not a tested quiet lookup either.") +
        " $SCREEN_LEFT_ALONE",
    nextAction = "Use a direct app action, or choose Open with me if you want visible help as a new request. " +
        "Nothing was moved onto your screen.",
)

private fun incompatibleHost() = RouteDecision.Rejected(
    code = ReasonCode.HOST_INCOMPATIBLE,
    explanation = "MorphyHost answered, but this app cannot use that build. Quiet mode stays off. $SCREEN_LEFT_ALONE",
    nextAction = "Update the host before retrying quietly, or choose Open with me for a separate visible session.",
)

private fun consentRequired() = RouteDecision.Rejected(
    code = ReasonCode.CONSENT_REQUIRED,
    explanation = "Quiet lookup needs permission before it starts. $SCREEN_LEFT_ALONE",
    nextAction = "Allow this lookup, or cancel. Choose Open with me only if you want a separate visible session.",
)

private fun busy() = RouteDecision.Rejected(
    code = ReasonCode.BUSY,
    explanation = "Another quiet session is already active on this device. $SCREEN_LEFT_ALONE",
    nextAction = "This request can wait without a screen. Retry when the current session finishes, or stop that session.",
)

private fun unsupported(input: RouteInput) = RouteDecision.Rejected(
    code = ReasonCode.UNSUPPORTED,
    explanation = "No tested quiet flow matches this request." +
        (if (input.hostAvailable) "" else " MorphyHost is not available, so a quiet display cannot run.") +
        " $SCREEN_LEFT_ALONE",
    nextAction = "Use a direct app action if one fits, or choose Open with me for visible help. Cancel leaves the phone as it is.",
)

private fun ambiguousDestination() = RouteDecision.Rejected(
    code = ReasonCode.AMBIGUOUS_DESTINATION,
    explanation = "A matching shortcut does not have a checked destination, so it was not opened. $SCREEN_LEFT_ALONE",
    nextAction = "Pick an action whose destination is this app, or choose Open with me for visible help.",
)

/** Reviewed quiet flows. An empty registry means no package is eligible — the M0 default. */
data class CapabilityEntry(
    val packageName: String,
    val operation: String,
    val version: String? = null,
    val tested: Boolean,
    val access: String,
    val sideEffects: String,
    val usesNetwork: Boolean,
    val confirmation: String,
    val verification: String,
)

class CapabilityRegistry(private val entries: List<CapabilityEntry> = emptyList()) {
    fun quietLookup(packageName: String, version: String? = null): CapabilityEntry? = entries.firstOrNull {
        it.tested && it.operation == "lookup" && it.packageName == packageName &&
            (version == null || it.version == null || it.version == version)
    }
}

/** Only the latest live card can authorize visible operation. Copies and restored cards re-prompt. */
class OneShotChoice<T : Any> {
    private val pending = java.util.concurrent.atomic.AtomicReference<T?>()
    fun issue(choice: T): T = choice.also { pending.set(it) }
    fun consume(choice: T): Boolean = pending.compareAndSet(choice, null)
}

package bhupendra.morphy.core.assistantvoice

import bhupendra.morphy.core.handsfree.DenyCode
import bhupendra.morphy.core.handsfree.HandsFreeCall
import bhupendra.morphy.core.handsfree.HandsFreeMode
import bhupendra.morphy.core.handsfree.HandsFreeStartDecision
import bhupendra.morphy.core.handsfree.HandsFreeStartFacts
import bhupendra.morphy.core.handsfree.HandsFreeStartPolicy
import bhupendra.morphy.core.handsfree.HandsFreeTrigger

/**
 * Decisions for the assistant panel's hands-free control.
 *
 * The panel may call the live session only after an explicit [HandsFreeIntent.Start] survives these checks.
 * Nothing here opens a microphone. Dictation and hands-free share one mic, so a start while one-shot
 * dictation is up becomes [HandsFreeDecision.ReleaseDictationThenStart] and [DictationHandoff] waits until
 * that capture has actually stopped. A second observation of "not listening" does not start again.
 */
enum class HandsFreePhase { Off, Connecting, Listening, Thinking, Speaking }

enum class HandsFreeIntent { Start, Stop }

enum class BlockReason {
    AssistantRoleMissing,
    NotUserInitiated,
    DeviceLocked,
    PhoneCall,
    AudioBusy,
    AiDisabled,
    GoogleKeyMissing,
    MicrophoneMissing,
    OverBudget,
    Offline,
    ForegroundServiceRestricted,
    DictationDraft,
    DictationBusy,
}

enum class GuidanceAction { Settings, Microphone, AssistantRole, OpenMorphy }

data class VoiceGuidance(
    val message: String,
    val actions: List<GuidanceAction> = emptyList(),
)

data class HandsFreeFacts(
    val phase: HandsFreePhase,
    /** [RoleManager.ROLE_ASSISTANT] is both available and held. The panel must not request it on its own. */
    val assistantRoleHeld: Boolean,
    val assistantRoleAvailable: Boolean,
    /** Keyguard is down and the device is unlocked. Hands-free does not dismiss the lock screen. */
    val deviceUnlocked: Boolean,
    val microphoneGranted: Boolean,
    val aiEnabled: Boolean,
    val googleKeyPresent: Boolean,
    val withinBudget: Boolean,
    /** False only for a caller that did not come from the hands-free control. The panel passes true on that tap. */
    val userGesture: Boolean = true,
    val call: HandsFreeCall = HandsFreeCall.Idle,
    val audioMode: HandsFreeMode = HandsFreeMode.Normal,
    val budgetCapUsd: Double = 0.0,
    /** Process state allows a microphone foreground service. The recorder stays closed until that service is promoted. */
    val foregroundServiceAllowed: Boolean,
    val dictationListening: Boolean,
    val dictationDraft: String,
    val textBusy: Boolean,
    /** False when the phone has no validated network. Hands-free stays off and typing still works. */
    val online: Boolean = true,
)

sealed interface HandsFreeDecision {
    data object Start : HandsFreeDecision
    data object ReleaseDictationThenStart : HandsFreeDecision
    data object Stop : HandsFreeDecision
    data object Ignore : HandsFreeDecision
    data class Rejected(val reason: BlockReason) : HandsFreeDecision
}

data class AssistantVoiceModel(
    val phase: HandsFreePhase,
    /** Stable hands-free label. Null while hands-free is off and no handoff is waiting. */
    val statusLabel: String?,
    val showHandsFreeEntry: Boolean,
    val stopHandsFree: Boolean,
    val stopText: Boolean,
    val dictationEnabled: Boolean,
    /** Keyboard send and the send button. False while hands-free owns the turn, so a typed draft is kept. */
    val acceptTypedSend: Boolean,
)

enum class TrailingControl { None, Send, StopText, StopHandsFree }

/** Same thresholds as [android.app.ActivityManager.RunningAppProcessInfo]. Lower is more foreground. */
object ProcessImportance {
    const val FOREGROUND = 100
    const val VISIBLE = 200
    const val PERCEPTIBLE = 230
}

fun phaseLabel(phase: HandsFreePhase): String = when (phase) {
    HandsFreePhase.Off -> ""
    HandsFreePhase.Connecting -> "Connecting"
    HandsFreePhase.Listening -> "Listening"
    HandsFreePhase.Thinking -> "Thinking"
    HandsFreePhase.Speaking -> "Speaking"
}

/**
 * A visible app may start a microphone foreground service. A voice-session window is only treated as that
 * visibility through [ProcessImportance.PERCEPTIBLE]; a cached or service process is not.
 */
fun microphoneForegroundServiceAllowed(processImportance: Int, sessionVisible: Boolean): Boolean {
    if (processImportance <= ProcessImportance.VISIBLE) return true
    return sessionVisible && processImportance <= ProcessImportance.PERCEPTIBLE
}

/**
 * Why [HandsFreeIntent.Start] must not call the live client. Null when the product gates are clear.
 * Keyguard, call, audio mode, AI, key, microphone, and budget come from [HandsFreeStartPolicy].
 * The assistant role and a microphone foreground service are checked here because that policy does not see them.
 */
fun blockReason(facts: HandsFreeFacts): BlockReason? {
    if (facts.phase != HandsFreePhase.Off) return null
    if (!facts.assistantRoleHeld) return BlockReason.AssistantRoleMissing
    val start = HandsFreeStartPolicy.decide(facts.toStartFacts())
    if (start is HandsFreeStartDecision.Deny) return start.code.toBlockReason()
    if (!facts.foregroundServiceAllowed) return BlockReason.ForegroundServiceRestricted
    return null
}

private fun HandsFreeFacts.toStartFacts() = HandsFreeStartFacts(
    trigger = if (userGesture) HandsFreeTrigger.UserGesture else HandsFreeTrigger.Unknown,
    keyguardLocked = !deviceUnlocked,
    call = call,
    mode = audioMode,
    aiEnabled = aiEnabled,
    hasApiKey = googleKeyPresent,
    micGranted = microphoneGranted,
    overBudget = !withinBudget,
    budgetCapUsd = budgetCapUsd,
    online = online,
)

private fun DenyCode.toBlockReason(): BlockReason = when (this) {
    DenyCode.NotUserInitiated -> BlockReason.NotUserInitiated
    DenyCode.KeyguardLocked -> BlockReason.DeviceLocked
    DenyCode.PhoneCall -> BlockReason.PhoneCall
    DenyCode.AudioBusy -> BlockReason.AudioBusy
    DenyCode.AiDisabled -> BlockReason.AiDisabled
    DenyCode.MissingApiKey -> BlockReason.GoogleKeyMissing
    DenyCode.MissingMic -> BlockReason.MicrophoneMissing
    DenyCode.OverBudget -> BlockReason.OverBudget
    DenyCode.Offline -> BlockReason.Offline
}

fun decideHandsFree(facts: HandsFreeFacts, intent: HandsFreeIntent): HandsFreeDecision = when (intent) {
    HandsFreeIntent.Stop -> if (facts.phase == HandsFreePhase.Off) HandsFreeDecision.Ignore else HandsFreeDecision.Stop
    HandsFreeIntent.Start -> when {
        facts.phase != HandsFreePhase.Off -> HandsFreeDecision.Ignore
        else -> blockReason(facts)?.let { HandsFreeDecision.Rejected(it) }
            ?: when {
                facts.dictationListening && facts.dictationDraft.isNotBlank() -> HandsFreeDecision.Rejected(BlockReason.DictationDraft)
                facts.dictationListening -> HandsFreeDecision.ReleaseDictationThenStart
                else -> HandsFreeDecision.Start
            }
    }
}

fun guidance(reason: BlockReason, assistantRoleAvailable: Boolean = true, budgetCapUsd: Double = 0.0): VoiceGuidance = when (reason) {
    BlockReason.AssistantRoleMissing -> if (assistantRoleAvailable) VoiceGuidance(
        "Set Morphy as your assistant to use hands-free. Morphy won't switch that for you.",
        listOf(GuidanceAction.AssistantRole),
    ) else VoiceGuidance(
        "Hands-free needs the assistant role, and this phone doesn't offer that choice. Open Morphy to talk there.",
        listOf(GuidanceAction.OpenMorphy),
    )
    BlockReason.NotUserInitiated -> VoiceGuidance(HandsFreeStartPolicy.MSG_NOT_USER)
    BlockReason.DeviceLocked -> VoiceGuidance(HandsFreeStartPolicy.MSG_KEYGUARD)
    BlockReason.PhoneCall -> VoiceGuidance(HandsFreeStartPolicy.MSG_CALL)
    BlockReason.AudioBusy -> VoiceGuidance(HandsFreeStartPolicy.MSG_AUDIO)
    BlockReason.AiDisabled -> VoiceGuidance(
        HandsFreeStartPolicy.MSG_AI_OFF + " Typing still works.",
        listOf(GuidanceAction.Settings),
    )
    BlockReason.GoogleKeyMissing -> VoiceGuidance(
        HandsFreeStartPolicy.MSG_NO_KEY + " Typing and dictation still work.",
        listOf(GuidanceAction.Settings),
    )
    BlockReason.MicrophoneMissing -> VoiceGuidance(
        "Allow the microphone for hands-free. Typing still works.",
        listOf(GuidanceAction.Microphone),
    )
    BlockReason.OverBudget -> VoiceGuidance(
        HandsFreeStartPolicy.budgetMessage(budgetCapUsd),
        listOf(GuidanceAction.Settings),
    )
    BlockReason.Offline -> VoiceGuidance(HandsFreeStartPolicy.MSG_OFFLINE)
    BlockReason.ForegroundServiceRestricted -> VoiceGuidance(
        HandsFreeStartPolicy.MSG_FOREGROUND,
        listOf(GuidanceAction.OpenMorphy),
    )
    BlockReason.DictationDraft -> VoiceGuidance("Send or clear what you dictated, then start hands-free.")
    BlockReason.DictationBusy -> VoiceGuidance("Dictation still has the microphone. Stop listening, then start hands-free.")
}

/** Shown before a tap when hands-free cannot work because the key or the microphone is missing. */
fun proactiveVoiceGuidance(microphoneGranted: Boolean, googleKeyPresent: Boolean): VoiceGuidance? = when {
    microphoneGranted && googleKeyPresent -> null
    !microphoneGranted && !googleKeyPresent -> VoiceGuidance(
        "Add a Google AI key in Settings → Voice and allow the microphone for hands-free. Typing still works.",
        listOf(GuidanceAction.Settings, GuidanceAction.Microphone),
    )
    !googleKeyPresent -> VoiceGuidance(
        "Add your Google AI key in Settings → Voice for hands-free. Typing and dictation still work.",
        listOf(GuidanceAction.Settings),
    )
    else -> VoiceGuidance(
        "Allow the microphone for hands-free. Typing still works.",
        listOf(GuidanceAction.Microphone),
    )
}

fun assistantVoiceModel(phase: HandsFreePhase, awaitingMic: Boolean, textBusy: Boolean): AssistantVoiceModel {
    val live = phase != HandsFreePhase.Off
    val holdingMic = live || awaitingMic
    return AssistantVoiceModel(
        phase = phase,
        statusLabel = when {
            live -> phaseLabel(phase)
            awaitingMic -> phaseLabel(HandsFreePhase.Connecting)
            else -> null
        },
        showHandsFreeEntry = !holdingMic,
        stopHandsFree = holdingMic,
        stopText = textBusy && !holdingMic,
        dictationEnabled = !holdingMic,
        acceptTypedSend = !holdingMic,
    )
}

fun trailingControl(model: AssistantVoiceModel, draftPresent: Boolean): TrailingControl = when {
    model.stopHandsFree -> TrailingControl.StopHandsFree
    model.stopText -> TrailingControl.StopText
    draftPresent -> TrailingControl.Send
    else -> TrailingControl.None
}

/** Placeholder while the field is empty. Hands-free shows the phase word, not the live caption. */
fun draftPlaceholder(phase: HandsFreePhase, dictationListening: Boolean, hasScreen: Boolean): String = when (phase) {
    HandsFreePhase.Off -> when {
        dictationListening -> "Go ahead…"
        hasScreen -> "Ask about this screen, or anything"
        else -> "Ask or do anything"
    }
    else -> phaseLabel(phase)
}

sealed interface HandoffStep {
    data object None : HandoffStep
    data object ReleaseDictation : HandoffStep
    data object StartLive : HandoffStep
    data object Stop : HandoffStep
    data class Rejected(val reason: BlockReason) : HandoffStep
}

/**
 * Remembers an explicit start that is waiting for one-shot dictation to drop the microphone.
 * Call [onDictationListening] from a collector, including after recomposition: only the change to
 * not-listening while waiting starts live, and it does so once.
 */
class DictationHandoff {
    private var waiting = false
    val awaitingMic: Boolean get() = waiting

    fun request(decision: HandsFreeDecision): HandoffStep = when (decision) {
        HandsFreeDecision.Start -> {
            waiting = false
            HandoffStep.StartLive
        }
        HandsFreeDecision.ReleaseDictationThenStart -> {
            waiting = true
            HandoffStep.ReleaseDictation
        }
        HandsFreeDecision.Stop -> {
            waiting = false
            HandoffStep.Stop
        }
        HandsFreeDecision.Ignore -> HandoffStep.None
        is HandsFreeDecision.Rejected -> {
            waiting = false
            HandoffStep.Rejected(decision.reason)
        }
    }

    fun onDictationListening(listening: Boolean): HandoffStep {
        if (!waiting || listening) return HandoffStep.None
        waiting = false
        return HandoffStep.StartLive
    }

    fun onReleaseTimedOut(stillListening: Boolean): HandoffStep {
        if (!waiting) return HandoffStep.None
        if (!stillListening) return onDictationListening(false)
        waiting = false
        return HandoffStep.Rejected(BlockReason.DictationBusy)
    }

    fun cancel() {
        waiting = false
    }
}

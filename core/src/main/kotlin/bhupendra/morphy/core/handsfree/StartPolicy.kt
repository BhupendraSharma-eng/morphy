package bhupendra.morphy.core.handsfree

/**
 * Who may open a hands-free session. The session never arms itself: no wake word, no restart after
 * process death, and no start from the lock screen.
 */
object HandsFreeLimits {
    const val IDLE_MS = 60_000L
    const val armsWakeWord = false
    const val restartsAfterProcessDeath = false
}

enum class HandsFreeTrigger {
    /** The person asked, from an unlocked, visible activity (hold the orb). */
    UserGesture,
    Keyguard,
    AlwaysListening,
    ServiceRestart,
    NotificationAction,
    Unknown,
}

enum class DenyCode {
    NotUserInitiated,
    KeyguardLocked,
    PhoneCall,
    AudioBusy,
    AiDisabled,
    MissingApiKey,
    MissingMic,
    OverBudget,
    Offline,
}

data class HandsFreeStartFacts(
    val trigger: HandsFreeTrigger,
    val keyguardLocked: Boolean,
    val call: HandsFreeCall,
    val mode: HandsFreeMode,
    val aiEnabled: Boolean,
    val hasApiKey: Boolean,
    val micGranted: Boolean,
    val overBudget: Boolean,
    val budgetCapUsd: Double = 0.0,
    /** False when the phone has no validated network. Typing stays available; the microphone stays closed. */
    val online: Boolean = true,
)

sealed interface HandsFreeStartDecision {
    data object Allow : HandsFreeStartDecision
    data class Deny(val code: DenyCode, val message: String) : HandsFreeStartDecision
}

object HandsFreeStartPolicy {
    const val MSG_NOT_USER = "Hands-free only starts when you ask for it."
    const val MSG_KEYGUARD = "Unlock the phone to start hands-free."
    const val MSG_CALL = "A call is using the phone — hands-free stays off."
    const val MSG_AUDIO = "Something else is using the audio — hands-free stays off."
    const val MSG_AI_OFF = "AI is off — turn it on in Settings for hands-free."
    const val MSG_NO_KEY = "Add your Google AI key in Settings → Voice for hands-free."
    const val MSG_MIC = "mic"
    const val MSG_OFFLINE = "You're offline. You can still type."
    const val MSG_FOREGROUND = "Hands-free can't keep the microphone from this screen. Open Morphy and start it there."

    fun overBudget(capUsd: Double, spentUsd: Double): Boolean = capUsd > 0 && spentUsd >= capUsd

    fun budgetMessage(capUsd: Double): String =
        "This month's hands-free budget (\$${"%.0f".format(capUsd)}) is used up — raise it in Settings → Voice."

    fun decide(facts: HandsFreeStartFacts): HandsFreeStartDecision {
        val modeStops = HandsFreeGuardPolicy.onMode(facts.mode) == HandsFreeReaction.Stop
        val code = when {
            facts.trigger != HandsFreeTrigger.UserGesture -> DenyCode.NotUserInitiated
            facts.keyguardLocked -> DenyCode.KeyguardLocked
            facts.call != HandsFreeCall.Idle -> DenyCode.PhoneCall
            modeStops && facts.mode != HandsFreeMode.Other -> DenyCode.PhoneCall
            facts.mode != HandsFreeMode.Normal -> DenyCode.AudioBusy
            !facts.aiEnabled -> DenyCode.AiDisabled
            !facts.hasApiKey -> DenyCode.MissingApiKey
            !facts.online -> DenyCode.Offline
            !facts.micGranted -> DenyCode.MissingMic
            facts.overBudget -> DenyCode.OverBudget
            else -> null
        } ?: return HandsFreeStartDecision.Allow
        return HandsFreeStartDecision.Deny(code, message(code, facts.budgetCapUsd))
    }

    fun message(code: DenyCode, budgetCapUsd: Double = 0.0): String = when (code) {
        DenyCode.NotUserInitiated -> MSG_NOT_USER
        DenyCode.KeyguardLocked -> MSG_KEYGUARD
        DenyCode.PhoneCall -> MSG_CALL
        DenyCode.AudioBusy -> MSG_AUDIO
        DenyCode.AiDisabled -> MSG_AI_OFF
        DenyCode.MissingApiKey -> MSG_NO_KEY
        DenyCode.MissingMic -> MSG_MIC
        DenyCode.OverBudget -> budgetMessage(budgetCapUsd)
        DenyCode.Offline -> MSG_OFFLINE
    }
}

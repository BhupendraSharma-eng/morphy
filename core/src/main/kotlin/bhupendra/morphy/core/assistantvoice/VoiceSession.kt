package bhupendra.morphy.core.assistantvoice

import bhupendra.morphy.core.handsfree.HandsFreeCall
import bhupendra.morphy.core.handsfree.HandsFreeGuardPolicy
import bhupendra.morphy.core.handsfree.HandsFreeMode
import bhupendra.morphy.core.handsfree.HandsFreeReaction
import java.util.concurrent.atomic.AtomicInteger

/**
 * One recognition or dictation attempt.
 * [open] invalidates the previous token. [seal] drops a result that arrives after cancel, hide, or stop.
 * A late callback cannot land on the next session.
 */
class CallbackFence {
    private val generation = AtomicInteger(0)

    fun open(): Int = generation.incrementAndGet()

    fun seal() {
        generation.incrementAndGet()
    }

    fun accept(token: Int): Boolean = token != 0 && generation.get() == token
}

enum class TypedSubmit {
    Ignore,
    Local,
    Cloud,
    OfflineFallback,
    AiDisabled,
    ProviderMissing,
}

object TypedFallback {
    const val AI_OFF = "AI is off. You can still type for apps, alarms, timers, and music."
    const val HANDS_FREE_OWNS_TURN = "Hands-free is on. Stop it to send a typed question. Your draft is still here."
    const val NO_RECOGNIZER = "Voice input isn't available on this phone. You can still type."
}

/**
 * Typed text stays on the phone when the network or a model is unavailable.
 * [handledOnDevice] is a local command or a demo lookup and wins over every cloud gate.
 */
fun typedSubmit(
    textBlank: Boolean,
    handledOnDevice: Boolean,
    aiEnabled: Boolean,
    hasProvider: Boolean,
    online: Boolean,
): TypedSubmit = when {
    textBlank -> TypedSubmit.Ignore
    handledOnDevice -> TypedSubmit.Local
    !aiEnabled -> TypedSubmit.AiDisabled
    !hasProvider -> TypedSubmit.ProviderMissing
    !online -> TypedSubmit.OfflineFallback
    else -> TypedSubmit.Cloud
}

sealed interface DictationDecision {
    data object Start : DictationDecision
    data object BusyWithHandsFree : DictationDecision
    data class KeepTyping(val guidance: VoiceGuidance) : DictationDecision
}

/**
 * One-shot dictation opens the microphone only from an explicit tap, and only when hands-free is off,
 * the phone is unlocked, no call owns the audio route, and a recognizer can run. Otherwise the user keeps typing.
 */
fun decideDictation(
    handsFreeActive: Boolean,
    deviceUnlocked: Boolean,
    call: HandsFreeCall,
    mode: HandsFreeMode,
    online: Boolean,
    recognizerAvailable: Boolean,
): DictationDecision = when {
    handsFreeActive -> DictationDecision.BusyWithHandsFree
    !deviceUnlocked -> DictationDecision.KeepTyping(guidance(BlockReason.DeviceLocked))
    call != HandsFreeCall.Idle ||
        (HandsFreeGuardPolicy.onMode(mode) == HandsFreeReaction.Stop && mode != HandsFreeMode.Other) ->
        DictationDecision.KeepTyping(guidance(BlockReason.PhoneCall))
    !HandsFreeGuardPolicy.captureAllowed(mode) -> DictationDecision.KeepTyping(guidance(BlockReason.AudioBusy))
    !online -> DictationDecision.KeepTyping(guidance(BlockReason.Offline))
    !recognizerAvailable -> DictationDecision.KeepTyping(VoiceGuidance(TypedFallback.NO_RECOGNIZER))
    else -> DictationDecision.Start
}

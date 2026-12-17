package bhupendra.morphy.core.handsfree

/** Device audio mode, without Android constants, so the guard can be tested on the JVM. */
enum class HandsFreeMode {
    Normal,
    Ringtone,
    InCall,
    InCommunication,
    CallScreening,
    /** Anything we do not recognise. Fail closed: do not start, and stop if it appears mid-session. */
    Other,
}

enum class HandsFreeCall { Idle, Ringing, OffHook }

enum class HandsFreeFocus {
    Gain,
    Loss,
    LossTransient,
    LossTransientCanDuck,
    Unknown,
}

enum class HandsFreeReaction {
    Continue,
    Duck,
    Unduck,
    InterruptPlayback,
    Stop,
}

enum class PlaybackAct { None, LowerVolume, FullVolume, Flush }

enum class CaptureAct { Open, Muted }

/**
 * Call and audio-focus guards. A cellular or VoIP call, or any mode other than normal, ends the
 * session. A transient focus loss flushes playback; a duck lowers it. Unknown focus changes stop
 * rather than leaving the microphone open.
 */
object HandsFreeGuardPolicy {
    fun onMode(mode: HandsFreeMode): HandsFreeReaction = when (mode) {
        HandsFreeMode.Normal -> HandsFreeReaction.Continue
        HandsFreeMode.Ringtone,
        HandsFreeMode.InCall,
        HandsFreeMode.InCommunication,
        HandsFreeMode.CallScreening,
        HandsFreeMode.Other -> HandsFreeReaction.Stop
    }

    fun onCall(call: HandsFreeCall): HandsFreeReaction = when (call) {
        HandsFreeCall.Idle -> HandsFreeReaction.Continue
        HandsFreeCall.Ringing, HandsFreeCall.OffHook -> HandsFreeReaction.Stop
    }

    /** Locking the phone ends the session. Hands-free does not dismiss the keyguard or keep the mic. */
    fun onKeyguard(locked: Boolean): HandsFreeReaction =
        if (locked) HandsFreeReaction.Stop else HandsFreeReaction.Continue

    /** Capture is allowed only on the normal media route, so a call's mode is left alone. */
    fun captureAllowed(mode: HandsFreeMode): Boolean = mode == HandsFreeMode.Normal

    fun onFocus(focus: HandsFreeFocus, mode: HandsFreeMode): HandsFreeReaction {
        if (onMode(mode) == HandsFreeReaction.Stop) return HandsFreeReaction.Stop
        return when (focus) {
            HandsFreeFocus.Gain -> HandsFreeReaction.Unduck
            HandsFreeFocus.LossTransient -> HandsFreeReaction.InterruptPlayback
            HandsFreeFocus.LossTransientCanDuck -> HandsFreeReaction.Duck
            HandsFreeFocus.Loss, HandsFreeFocus.Unknown -> HandsFreeReaction.Stop
        }
    }

    fun playbackFor(reaction: HandsFreeReaction): PlaybackAct = when (reaction) {
        HandsFreeReaction.Continue -> PlaybackAct.None
        HandsFreeReaction.Duck -> PlaybackAct.LowerVolume
        HandsFreeReaction.Unduck -> PlaybackAct.FullVolume
        HandsFreeReaction.InterruptPlayback, HandsFreeReaction.Stop -> PlaybackAct.Flush
    }

    /** Transient losses must not keep streaming the other app's audio to the model. */
    fun captureFor(reaction: HandsFreeReaction): CaptureAct = when (reaction) {
        HandsFreeReaction.InterruptPlayback, HandsFreeReaction.Stop -> CaptureAct.Muted
        else -> CaptureAct.Open
    }
}

/**
 * Why a running session must drop the microphone. Null when the route is still ours.
 * Lock and an active call win over a merely unusual mode.
 */
fun sessionInterrupt(keyguardLocked: Boolean, call: HandsFreeCall, mode: HandsFreeMode): DenyCode? = when {
    HandsFreeGuardPolicy.onKeyguard(keyguardLocked) == HandsFreeReaction.Stop -> DenyCode.KeyguardLocked
    call != HandsFreeCall.Idle -> DenyCode.PhoneCall
    HandsFreeGuardPolicy.onMode(mode) == HandsFreeReaction.Stop && mode != HandsFreeMode.Other -> DenyCode.PhoneCall
    !HandsFreeGuardPolicy.captureAllowed(mode) -> DenyCode.AudioBusy
    else -> null
}

sealed interface MicPermit {
    /** The foreground service has not been promoted. The recorder must stay closed. */
    data object AwaitForeground : MicPermit
    data object Open : MicPermit
    data class Stop(val code: DenyCode) : MicPermit
}

/** The recorder opens only after this generation's microphone foreground service is up, and only while the route is free. */
fun micPermit(
    foregroundPromoted: Boolean,
    keyguardLocked: Boolean,
    call: HandsFreeCall,
    mode: HandsFreeMode,
): MicPermit {
    if (!foregroundPromoted) return MicPermit.AwaitForeground
    val interrupt = sessionInterrupt(keyguardLocked, call, mode) ?: return MicPermit.Open
    return MicPermit.Stop(interrupt)
}

/**
 * Android's audio-mode and focus integers. They are framework constants (stable since API 8, with
 * call-screening added at API 30) so the guard can be tested without the Android SDK.
 */
object HandsFreeDeviceSignals {
    fun mode(androidMode: Int): HandsFreeMode = when (androidMode) {
        0 -> HandsFreeMode.Normal
        1 -> HandsFreeMode.Ringtone
        2 -> HandsFreeMode.InCall
        3 -> HandsFreeMode.InCommunication
        4 -> HandsFreeMode.CallScreening
        else -> HandsFreeMode.Other
    }

    fun focus(change: Int): HandsFreeFocus = when (change) {
        1 -> HandsFreeFocus.Gain
        -1 -> HandsFreeFocus.Loss
        -2 -> HandsFreeFocus.LossTransient
        -3 -> HandsFreeFocus.LossTransientCanDuck
        else -> HandsFreeFocus.Unknown
    }

    fun call(mode: HandsFreeMode): HandsFreeCall = when (mode) {
        HandsFreeMode.Ringtone, HandsFreeMode.CallScreening -> HandsFreeCall.Ringing
        HandsFreeMode.InCall, HandsFreeMode.InCommunication -> HandsFreeCall.OffHook
        HandsFreeMode.Normal, HandsFreeMode.Other -> HandsFreeCall.Idle
    }

    /** [android.telephony.TelephonyManager] call-state integers. Unknown and idle stay idle. */
    fun telephonyState(state: Int): HandsFreeCall = when (state) {
        1 -> HandsFreeCall.Ringing
        2 -> HandsFreeCall.OffHook
        else -> HandsFreeCall.Idle
    }

    /**
     * Audio mode wins when it already shows a call. A readable telephony state can show a ring
     * before the mode leaves normal. A missing telephony reading does not invent a call.
     */
    fun combinedCall(mode: HandsFreeMode, telephonyState: Int?): HandsFreeCall {
        val fromMode = call(mode)
        if (fromMode != HandsFreeCall.Idle) return fromMode
        return telephonyState?.let(::telephonyState) ?: HandsFreeCall.Idle
    }
}

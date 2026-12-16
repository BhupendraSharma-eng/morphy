package bhupendra.morphy.handsfree

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Handler
import android.os.Looper
import bhupendra.morphy.core.handsfree.AudioMutation
import bhupendra.morphy.core.handsfree.HandsFreeAudioPolicy
import bhupendra.morphy.core.handsfree.HandsFreeAudioPort
import bhupendra.morphy.core.handsfree.HandsFreeDeviceSignals
import bhupendra.morphy.core.handsfree.HandsFreeGuardPolicy
import bhupendra.morphy.core.handsfree.HandsFreeReaction
import bhupendra.morphy.core.handsfree.HandsFreeSessionGate
import bhupendra.morphy.core.handsfree.ListenerClaim
import bhupendra.morphy.core.handsfree.ListenerSlot
import bhupendra.morphy.core.handsfree.PlaybackUsage

enum class EngageResult { Granted, FocusDenied, StoppedByGuard }

/**
 * Focus, ducking, and teardown for one hands-free session.
 *
 * The track and recorder are released here. The global audio mode and the communication device are
 * not: writing either one switches Bluetooth off A2DP and takes Dolby off the mix, and writing the
 * old mode back can clobber a call that started while we were up.
 */
class HandsFreeAudioHost(
    private val context: Context,
    private val audio: AudioManager,
    private val gate: HandsFreeSessionGate,
    private val onReleasePlayback: () -> Unit,
    private val onReleaseCapture: () -> Unit,
) : HandsFreeAudioPort {
    private val main = Handler(Looper.getMainLooper())
    private var focusRequest: AudioFocusRequest? = null
    private var modeListener: AudioManager.OnModeChangedListener? = null
    private var reactionSink: ((HandsFreeReaction) -> Unit)? = null
    private var boundGen = 0

    fun attributes(): AudioAttributes {
        val usage = when (HandsFreeAudioPolicy.playbackUsage()) {
            PlaybackUsage.AssistantSpeech -> AudioAttributes.USAGE_ASSISTANT
            PlaybackUsage.VoiceCommunication -> error("hands-free refuses voice-communication playback")
        }
        return AudioAttributes.Builder().setUsage(usage).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()
    }

    fun engage(gen: Int, onReaction: (HandsFreeReaction) -> Unit): EngageResult {
        if (!gate.isOpen(gen)) return EngageResult.StoppedByGuard
        val focusClaim = gate.acquireListener(gen, ListenerSlot.Focus)
        val modeClaim = gate.acquireListener(gen, ListenerSlot.Mode)
        if (focusClaim == ListenerClaim.Closed || modeClaim == ListenerClaim.Closed) return EngageResult.StoppedByGuard
        if (focusClaim == ListenerClaim.Busy || modeClaim == ListenerClaim.Busy) return EngageResult.FocusDenied
        reactionSink = onReaction
        boundGen = gen
        val granted = runCatching { HandsFreeAudioPolicy.applyEngage(this) }.getOrDefault(false)
        if (!gate.isOpen(gen)) return EngageResult.StoppedByGuard
        if (!granted) return EngageResult.FocusDenied
        if (HandsFreeGuardPolicy.onMode(HandsFreeDeviceSignals.mode(audio.mode)) == HandsFreeReaction.Stop) {
            onReaction(HandsFreeReaction.Stop)
            return EngageResult.StoppedByGuard
        }
        return if (gate.isOpen(gen)) EngageResult.Granted else EngageResult.StoppedByGuard
    }

    fun release(gen: Int) {
        runCatching { HandsFreeAudioPolicy.applyRelease(this) }
        gate.releaseListener(gen, ListenerSlot.Focus)
        gate.releaseListener(gen, ListenerSlot.Mode)
        if (boundGen == gen) {
            boundGen = 0
            reactionSink = null
        }
    }

    fun duck(track: AudioTrack?, ducked: Boolean) {
        runCatching { track?.setVolume(if (ducked) 0.25f else 1f) }
    }

    fun flush(track: AudioTrack?, resume: Boolean) {
        runCatching {
            track?.pause()
            track?.flush()
            if (resume) track?.play()
        }
    }

    override fun requestFocus(): Boolean {
        val listener = AudioManager.OnAudioFocusChangeListener { change ->
            deliver(HandsFreeGuardPolicy.onFocus(HandsFreeDeviceSignals.focus(change), HandsFreeDeviceSignals.mode(audio.mode)))
        }
        val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
            .setAudioAttributes(attributes())
            .setOnAudioFocusChangeListener(listener, main)
            .setAcceptsDelayedFocusGain(false)
            .build()
        focusRequest = request
        val granted = runCatching {
            audio.requestAudioFocus(request) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        }.getOrDefault(false)
        if (!granted) {
            abandonFocus()
            return false
        }
        val modes = AudioManager.OnModeChangedListener { mode ->
            val reaction = HandsFreeGuardPolicy.onMode(HandsFreeDeviceSignals.mode(mode))
            if (reaction == HandsFreeReaction.Stop) deliver(reaction)
        }
        modeListener = modes
        runCatching { audio.addOnModeChangedListener(context.mainExecutor, modes) }
            .onFailure { modeListener = null }
        return true
    }

    override fun abandonFocus() {
        val modes = modeListener
        val request = focusRequest
        modeListener = null
        focusRequest = null
        if (modes != null) runCatching { audio.removeOnModeChangedListener(modes) }
        if (request != null) runCatching { audio.abandonAudioFocusRequest(request) }
    }

    override fun releasePlayback() = onReleasePlayback()

    override fun releaseCapture() = onReleaseCapture()

    override fun setGlobalMode() = refuse(AudioMutation.SetGlobalMode)

    override fun setCommunicationDevice() = refuse(AudioMutation.SetCommunicationDevice)

    override fun clearCommunicationDevice() = refuse(AudioMutation.ClearCommunicationDevice)

    override fun restorePreviousMode() = refuse(AudioMutation.RestorePreviousMode)

    private fun deliver(reaction: HandsFreeReaction) {
        reactionSink?.invoke(reaction)
    }

    private fun refuse(mutation: AudioMutation): Nothing =
        error("hands-free refuses global audio route change: $mutation")
}

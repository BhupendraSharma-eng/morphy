package bhupendra.morphy.core.handsfree

/**
 * What hands-free is allowed to do to audio. Playback is an assistant stream so the session ducks
 * with the rest of the phone's media route. It must not enter communication mode or set the
 * communication device: those switch Bluetooth off A2DP and take Dolby off the global mix.
 * Stopping abandons our focus and releases our own track and recorder. It does not write the
 * previous mode back and does not clear a communication device, because either write would change
 * a route some other call may now own.
 */
enum class PlaybackUsage { AssistantSpeech, VoiceCommunication }

/**
 * Capture stays off the voice-communication input. That source follows the phone strategy and can
 * pull Bluetooth off A2DP even when the session never changes the global mode.
 */
enum class CaptureSource { Microphone, VoiceRecognition, VoiceCommunication }

enum class AudioMutation {
    RequestFocus,
    AbandonFocus,
    ReleasePlayback,
    ReleaseCapture,
    SetGlobalMode,
    SetCommunicationDevice,
    ClearCommunicationDevice,
    RestorePreviousMode,
}

interface HandsFreeAudioPort {
    fun requestFocus(): Boolean
    fun abandonFocus()
    fun releasePlayback()
    fun releaseCapture()
    fun setGlobalMode()
    fun setCommunicationDevice()
    fun clearCommunicationDevice()
    fun restorePreviousMode()
}

object HandsFreeAudioPolicy {
    const val changesGlobalRoute = false

    fun playbackUsage(): PlaybackUsage = PlaybackUsage.AssistantSpeech

    fun captureSource(): CaptureSource = CaptureSource.VoiceRecognition

    fun engageMutations(): List<AudioMutation> = listOf(AudioMutation.RequestFocus)

    fun releaseMutations(): List<AudioMutation> = listOf(
        AudioMutation.AbandonFocus,
        AudioMutation.ReleasePlayback,
        AudioMutation.ReleaseCapture,
    )

    fun forbiddenMutations(): Set<AudioMutation> = setOf(
        AudioMutation.SetGlobalMode,
        AudioMutation.SetCommunicationDevice,
        AudioMutation.ClearCommunicationDevice,
        AudioMutation.RestorePreviousMode,
    )

    /** @return whether focus was granted. Any route-changing mutation is refused. */
    fun applyEngage(port: HandsFreeAudioPort): Boolean {
        var granted = false
        for (mutation in engageMutations()) {
            granted = when (mutation) {
                AudioMutation.RequestFocus -> port.requestFocus()
                else -> refuse(mutation)
            }
        }
        return granted
    }

    fun applyRelease(port: HandsFreeAudioPort) {
        for (mutation in releaseMutations()) {
            when (mutation) {
                AudioMutation.AbandonFocus -> port.abandonFocus()
                AudioMutation.ReleasePlayback -> port.releasePlayback()
                AudioMutation.ReleaseCapture -> port.releaseCapture()
                else -> refuse(mutation)
            }
        }
    }

    private fun refuse(mutation: AudioMutation): Nothing =
        error("hands-free refuses global audio route change: $mutation")
}

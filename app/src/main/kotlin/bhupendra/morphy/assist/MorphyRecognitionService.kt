package bhupendra.morphy.assist

import android.content.Intent
import android.media.AudioManager
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognitionService
import android.speech.SpeechRecognizer
import bhupendra.morphy.core.assistantvoice.CallbackFence
import bhupendra.morphy.core.handsfree.HandsFreeDeviceSignals
import bhupendra.morphy.core.handsfree.HandsFreeGuardPolicy
import bhupendra.morphy.device.Voice

/**
 * The assistant role requires a RecognitionService. This forwards an explicit listen request to the real
 * recognizer and does not open one on its own. A call's audio mode is left alone. Results after cancel,
 * destroy, or a newer request are dropped.
 */
class MorphyRecognitionService : RecognitionService() {
    private val fence = CallbackFence()
    private var inner: SpeechRecognizer? = null

    override fun onStartListening(intent: Intent, cb: Callback) {
        val audio = getSystemService(AudioManager::class.java)
        val mode = HandsFreeDeviceSignals.mode(audio?.mode ?: -1)
        if (audio == null || !HandsFreeGuardPolicy.captureAllowed(mode)) {
            releaseCapture()
            runCatching { cb.error(SpeechRecognizer.ERROR_RECOGNIZER_BUSY) }
            return
        }
        val target = Voice.systemRecognizer(this)
        if (target == null) {
            releaseCapture()
            runCatching { cb.error(SpeechRecognizer.ERROR_CLIENT) }
            return
        }
        val token = synchronized(fence) { fence.open() }
        val previous = inner
        inner = null
        previous?.cancel()
        previous?.destroy()
        val created = runCatching { SpeechRecognizer.createSpeechRecognizer(this, target) }.getOrElse {
            synchronized(fence) { fence.seal() }
            runCatching { cb.error(SpeechRecognizer.ERROR_CLIENT) }
            return
        }
        inner = created
        created.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) = forward { cb.readyForSpeech(params ?: Bundle()) }
            override fun onBeginningOfSpeech() = forward { cb.beginningOfSpeech() }
            override fun onRmsChanged(rmsdB: Float) = forward { cb.rmsChanged(rmsdB) }
            override fun onBufferReceived(buffer: ByteArray?) = forward { cb.bufferReceived(buffer ?: ByteArray(0)) }
            override fun onEndOfSpeech() = forward { cb.endOfSpeech() }
            override fun onError(error: Int) = forward { cb.error(error) }
            override fun onResults(results: Bundle?) = forward { cb.results(results ?: Bundle()) }
            override fun onPartialResults(partialResults: Bundle?) = forward { cb.partialResults(partialResults ?: Bundle()) }
            override fun onEvent(eventType: Int, params: Bundle?) = Unit

            private fun forward(block: () -> Unit) {
                synchronized(fence) {
                    if (!fence.accept(token)) return
                    runCatching(block)
                }
            }
        })
        runCatching { created.startListening(intent) }.onFailure {
            synchronized(fence) { fence.seal() }
            inner = null
            created.destroy()
            runCatching { cb.error(SpeechRecognizer.ERROR_CLIENT) }
        }
    }

    private fun releaseCapture() {
        val current = synchronized(fence) {
            fence.seal()
            val owned = inner
            inner = null
            owned
        }
        current?.cancel()
        current?.destroy()
    }

    override fun onStopListening(cb: Callback) {
        inner?.stopListening()
    }

    override fun onCancel(cb: Callback) = releaseCapture()

    override fun onDestroy() {
        releaseCapture()
        super.onDestroy()
    }
}

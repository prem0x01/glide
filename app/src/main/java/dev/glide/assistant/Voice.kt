package dev.glide.assistant

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.util.Log
import java.util.Locale

/** Speech in (Android's recognizer, on-device when the phone has it) and speech out (Android TTS). */
class Voice(private val ctx: Context) {

    private var recognizer: SpeechRecognizer? = null
    private var tts: TextToSpeech? = null
    private var ttsReady = false

    init {
        tts = TextToSpeech(ctx) { status ->
            ttsReady = status == TextToSpeech.SUCCESS
            if (ttsReady) {
                tts?.language = Locale.getDefault()
                tts?.setSpeechRate(1.15f)
            }
        }
    }

    /** Which recognizer worked last; tried first next time. */
    private var preferOnDevice = false

    /**
     * Must be called on the main thread. Starts with the phone's standard recognizer and, on
     * errors that mean "this recognizer can't serve us", retries once with the other one.
     */
    private var onLevel: (Float) -> Unit = {}
    private val handler = android.os.Handler(android.os.Looper.getMainLooper())
    /** End listening this long after the words stop changing, instead of the recognizer's ~1 s+ silence wait. */
    private val endOfSpeech = Runnable { recognizer?.stopListening() }

    fun listen(onLevel: (Float) -> Unit, onPartial: (String) -> Unit, onFinal: (String) -> Unit, onError: (String) -> Unit) {
        stopSpeaking()
        this.onLevel = onLevel
        start(preferOnDevice, retried = false, onPartial, onFinal, onError)
    }

    private fun start(
        onDevice: Boolean, retried: Boolean,
        onPartial: (String) -> Unit, onFinal: (String) -> Unit, onError: (String) -> Unit,
    ) {
        recognizer?.let { it.cancel(); it.destroy() }
        recognizer = null
        val useOnDevice = onDevice && SpeechRecognizer.isOnDeviceRecognitionAvailable(ctx)
        if (!useOnDevice && !SpeechRecognizer.isRecognitionAvailable(ctx)) {
            if (!retried && SpeechRecognizer.isOnDeviceRecognitionAvailable(ctx)) {
                return start(true, true, onPartial, onFinal, onError)
            }
            onError("No speech recognizer on this phone. Install or enable Google app voice typing."); return
        }
        val r = if (useOnDevice) SpeechRecognizer.createOnDeviceSpeechRecognizer(ctx)
        else SpeechRecognizer.createSpeechRecognizer(ctx)
        recognizer = r
        Log.i(TAG, "listening with ${if (useOnDevice) "on-device" else "standard"} recognizer")
        var finished = false
        r.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {}
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(rmsdB: Float) { onLevel(((rmsdB + 2f) / 12f).coerceIn(0f, 1f)) }
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() {}
            override fun onEvent(eventType: Int, params: Bundle?) {}
            var lastPartial = ""
            override fun onPartialResults(partial: Bundle?) {
                val p = partial?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull() ?: return
                if (p.isBlank() || p == lastPartial) return
                lastPartial = p
                onPartial(p)
                handler.removeCallbacks(endOfSpeech)
                handler.postDelayed(endOfSpeech, 650)
            }
            override fun onResults(results: Bundle?) {
                handler.removeCallbacks(endOfSpeech)
                if (finished) return
                finished = true
                preferOnDevice = useOnDevice
                val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
                if (text.isNullOrBlank()) onError("Didn't catch that. Tap and try again.") else onFinal(text)
            }
            override fun onError(error: Int) {
                handler.removeCallbacks(endOfSpeech)
                if (finished) return
                finished = true
                Log.w(TAG, "speech error $error (${errorName(error)}) on ${if (useOnDevice) "on-device" else "standard"}")
                if (!retried && error in SWITCH_RECOGNIZER) {
                    r.destroy(); recognizer = null
                    start(!useOnDevice, true, onPartial, onFinal, onError)
                    return
                }
                onError(
                    when (error) {
                        SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "Didn't catch that. Tap and try again."
                        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "Microphone permission needed: open the Glide app"
                        SpeechRecognizer.ERROR_AUDIO -> "Couldn't open the microphone. Is another app using it?"
                        SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "Speech needs internet right now, or download the offline speech pack."
                        SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE, SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED ->
                            "Speech language pack missing. Download it in Settings → Google → Voice."
                        else -> "Mic error: ${errorName(error)}. Tap to retry."
                    }
                )
            }
        })
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, ctx.packageName)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
        }
        r.startListening(intent)
    }

    fun stopListening() { recognizer?.stopListening() }

    fun speak(text: String, onDone: () -> Unit = {}) {
        val t = tts
        if (!ttsReady || t == null || text.isBlank()) { onDone(); return }
        t.setOnUtteranceProgressListener(object : android.speech.tts.UtteranceProgressListener() {
            override fun onStart(id: String?) {}
            override fun onDone(id: String?) { handler.post(onDone) }
            @Deprecated("old API") override fun onError(id: String?) { handler.post(onDone) }
            override fun onStop(id: String?, interrupted: Boolean) { handler.post(onDone) }
        })
        t.speak(text, TextToSpeech.QUEUE_FLUSH, null, "glide")
    }

    fun stopSpeaking() { tts?.stop() }

    fun release() {
        recognizer?.destroy(); recognizer = null
        tts?.shutdown(); tts = null
    }

    companion object {
        private const val TAG = "GlideVoice"

        /** Errors that mean this recognizer can't serve us right now: try the other one. */
        private val SWITCH_RECOGNIZER = setOf(
            SpeechRecognizer.ERROR_CLIENT, SpeechRecognizer.ERROR_RECOGNIZER_BUSY,
            SpeechRecognizer.ERROR_SERVER, SpeechRecognizer.ERROR_SERVER_DISCONNECTED,
            SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT,
            SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED, SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE,
            SpeechRecognizer.ERROR_CANNOT_CHECK_SUPPORT, SpeechRecognizer.ERROR_TOO_MANY_REQUESTS,
        )

        fun errorName(e: Int) = when (e) {
            SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "network timeout"
            SpeechRecognizer.ERROR_NETWORK -> "network"
            SpeechRecognizer.ERROR_AUDIO -> "audio"
            SpeechRecognizer.ERROR_SERVER -> "server"
            SpeechRecognizer.ERROR_CLIENT -> "client"
            SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "no speech"
            SpeechRecognizer.ERROR_NO_MATCH -> "no match"
            SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "busy"
            SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "permission"
            SpeechRecognizer.ERROR_TOO_MANY_REQUESTS -> "too many requests"
            SpeechRecognizer.ERROR_SERVER_DISCONNECTED -> "disconnected"
            SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED -> "language not supported"
            SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE -> "language unavailable"
            SpeechRecognizer.ERROR_CANNOT_CHECK_SUPPORT -> "can't check support"
            else -> "code $e"
        }
    }
}

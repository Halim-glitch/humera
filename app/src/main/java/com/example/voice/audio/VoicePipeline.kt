package com.example.voice.audio

import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

private const val TAG = "HumeraVoice"

enum class VoiceControlCommand {
    STOP_LISTENING,
    BE_QUIET,
    CANCEL_EVERYTHING,
    SLEEP_MODE,
    WAKE_UP
}

class WakeWordEngine {
    fun detectControlCommand(transcript: String): VoiceControlCommand? {
        val norm = transcript.trim().lowercase()
        return when {
            norm.contains("stop listening") || norm.contains("sunna band") -> VoiceControlCommand.STOP_LISTENING
            norm.contains("be quiet") || norm.contains("chup raho") || norm.contains("shant") -> VoiceControlCommand.BE_QUIET
            norm.contains("cancel everything") || norm.contains("sab cancel") -> VoiceControlCommand.CANCEL_EVERYTHING
            norm.contains("humera sleep") || norm.contains("jarvis sleep") -> VoiceControlCommand.SLEEP_MODE
            norm.contains("humera wake up") || norm.contains("jarvis wake up") -> VoiceControlCommand.WAKE_UP
            else -> null
        }
    }

    fun matchesWakePhrase(transcript: String, configuredPhrase: String, sensitivity: Float): Boolean {
        val normText = transcript.trim().lowercase()
        val normPhrase = configuredPhrase.trim().lowercase()
        if (normText.isEmpty() || normPhrase.isEmpty()) return false
        if (normText.contains(normPhrase)) return true

        // Allow slight phonetic flexibility when sensitivity is high
        if (sensitivity >= 0.7f) {
            val wakeAliases = when {
                normPhrase.contains("humera") -> listOf("humera", "homera", "hey mera", "umera")
                normPhrase.contains("jarvis") -> listOf("jarvis", "hey jarvis", "ok jarvis")
                else -> listOf(normPhrase)
            }
            return wakeAliases.any { normText.contains(it) }
        }
        return false
    }

    fun stripWakePhrase(transcript: String, configuredPhrase: String): String {
        val regex = Regex("(?i)\\b${Regex.escape(configuredPhrase)}\\b[,\\s]*")
        return transcript.replace(regex, "").trim()
    }
}

class HumeraSpeechEngine(private val context: Context) {

    private val mainHandler = Handler(Looper.getMainLooper())
    private var speechRecognizer: SpeechRecognizer? = null

    private val _isListening = MutableStateFlow(false)
    val isListening: StateFlow<Boolean> = _isListening.asStateFlow()

    private val _partialText = MutableStateFlow("")
    val partialText: StateFlow<String> = _partialText.asStateFlow()

    private val _audioLevel = MutableStateFlow(0f)
    val audioLevel: StateFlow<Float> = _audioLevel.asStateFlow()

    fun isRecognitionAvailable(): Boolean = SpeechRecognizer.isRecognitionAvailable(context)

    fun startListening(
        languageSetting: String,
        onPartial: (String) -> Unit,
        onFinalResult: (String) -> Unit,
        onError: (String) -> Unit
    ) {
        mainHandler.post {
            if (!SpeechRecognizer.isRecognitionAvailable(context)) {
                _isListening.value = false
                onError("Android Speech Recognition service is not available on this device.")
                return@post
            }
            try {
                destroyRecognizerInternal()
                val recognizer = SpeechRecognizer.createSpeechRecognizer(context)
                speechRecognizer = recognizer

                recognizer.setRecognitionListener(object : RecognitionListener {
                    override fun onReadyForSpeech(params: Bundle?) {
                        _isListening.value = true
                        _partialText.value = ""
                    }

                    override fun onBeginningOfSpeech() {
                        _isListening.value = true
                    }

                    override fun onRmsChanged(rmsdB: Float) {
                        val normalized = ((rmsdB + 2f) / 12f).coerceIn(0f, 1f)
                        _audioLevel.value = normalized
                    }

                    override fun onBufferReceived(buffer: ByteArray?) = Unit

                    override fun onEndOfSpeech() {
                        _isListening.value = false
                        _audioLevel.value = 0f
                    }

                    override fun onError(error: Int) {
                        _isListening.value = false
                        _audioLevel.value = 0f
                        val message = when (error) {
                            SpeechRecognizer.ERROR_AUDIO -> "Audio recording error."
                            SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "Microphone permission required."
                            SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "Network error during speech recognition."
                            SpeechRecognizer.ERROR_NO_MATCH -> "No speech detected. Tap the core to try again."
                            SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "Listening timed out due to silence."
                            SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "Speech recognizer is busy."
                            else -> "Speech recognition error ($error)."
                        }
                        if (error != SpeechRecognizer.ERROR_CLIENT) {
                            onError(message)
                        }
                    }

                    override fun onResults(results: Bundle?) {
                        _isListening.value = false
                        _audioLevel.value = 0f
                        val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        val best = matches?.firstOrNull().orEmpty().trim()
                        _partialText.value = best
                        if (best.isNotEmpty()) {
                            onFinalResult(best)
                        } else {
                            onError("Could not understand speech.")
                        }
                    }

                    override fun onPartialResults(partialResults: Bundle?) {
                        val partial = partialResults
                            ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                            ?.firstOrNull()
                            .orEmpty()
                        if (partial.isNotBlank()) {
                            _partialText.value = partial
                            onPartial(partial)
                        }
                    }

                    override fun onEvent(eventType: Int, params: Bundle?) = Unit
                })

                val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                    putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                    putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
                    putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 1800L)
                    putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 1200L)
                    val localeTag = when (languageSetting) {
                        "Hindi" -> "hi-IN"
                        "Bengali" -> "bn-IN"
                        "English" -> "en-US"
                        else -> Locale.getDefault().toLanguageTag()
                    }
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE, localeTag)
                }
                recognizer.startListening(intent)
            } catch (e: Exception) {
                Log.e(TAG, "Failed to start SpeechRecognizer", e)
                _isListening.value = false
                onError(e.localizedMessage ?: "Failed to start voice listening.")
            }
        }
    }

    fun stopListening() {
        mainHandler.post {
            _isListening.value = false
            _audioLevel.value = 0f
            try {
                speechRecognizer?.stopListening()
                speechRecognizer?.cancel()
            } catch (e: Exception) {
                Log.w(TAG, "Error stopping SpeechRecognizer", e)
            }
        }
    }

    private fun destroyRecognizerInternal() {
        try {
            speechRecognizer?.destroy()
        } catch (_: Exception) {
        }
        speechRecognizer = null
    }

    fun release() {
        mainHandler.post {
            _isListening.value = false
            _audioLevel.value = 0f
            destroyRecognizerInternal()
        }
    }
}

class HumeraTtsEngine(private val context: Context) {

    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private var tts: TextToSpeech? = null
    private var isReady = false
    private val sessionCounter = AtomicLong(0L)
    private var focusRequest: AudioFocusRequest? = null

    private val _isSpeaking = MutableStateFlow(false)
    val isSpeaking: StateFlow<Boolean> = _isSpeaking.asStateFlow()

    init {
        tts = TextToSpeech(context.applicationContext) { status ->
            isReady = (status == TextToSpeech.SUCCESS)
            if (isReady) {
                tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(utteranceId: String?) {
                        _isSpeaking.value = true
                    }

                    override fun onDone(utteranceId: String?) {
                        _isSpeaking.value = false
                        abandonAudioFocus()
                    }

                    @Deprecated("Deprecated in Java")
                    override fun onError(utteranceId: String?) {
                        _isSpeaking.value = false
                        abandonAudioFocus()
                    }

                    override fun onError(utteranceId: String?, errorCode: Int) {
                        _isSpeaking.value = false
                        abandonAudioFocus()
                    }
                })
            } else {
                Log.w(TAG, "TextToSpeech initialization failed with status=$status")
            }
        }
    }

    fun speak(
        text: String,
        languageCode: String = "EN",
        speed: Float = 1.05f,
        volume: Float = 0.9f,
        flushExisting: Boolean = true
    ) {
        val cleanText = text.replace(Regex("[*_`#]"), "").trim()
        if (!isReady || cleanText.isBlank()) return

        val engine = tts ?: return
        val sessionId = sessionCounter.incrementAndGet()

        val targetLocale = when (languageCode.uppercase()) {
            "HI" -> Locale("hi", "IN")
            "BN" -> Locale("bn", "IN")
            else -> Locale.US
        }
        val langResult = engine.isLanguageAvailable(targetLocale)
        if (langResult >= TextToSpeech.LANG_AVAILABLE) {
            engine.language = targetLocale
        } else {
            engine.language = Locale.US
        }
        engine.setSpeechRate(speed.coerceIn(0.6f, 1.8f))
        engine.setPitch(1.0f)

        requestAudioFocus()
        val params = Bundle().apply {
            putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, volume.coerceIn(0.1f, 1.0f))
        }
        val queueMode = if (flushExisting) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD
        _isSpeaking.value = true
        engine.speak(cleanText, queueMode, params, "humera_tts_$sessionId")
    }

    /** Immediately interrupts active speech for barge-in or stop commands. */
    fun interruptImmediately() {
        sessionCounter.incrementAndGet()
        try {
            tts?.stop()
        } catch (_: Exception) {
        }
        _isSpeaking.value = false
        abandonAudioFocus()
    }

    private fun requestAudioFocus() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ASSISTANT)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                .build()
            focusRequest = req
            audioManager.requestAudioFocus(req)
        }
    }

    private fun abandonAudioFocus() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            focusRequest?.let { audioManager.abandonAudioFocusRequest(it) }
        }
    }

    fun release() {
        interruptImmediately()
        try {
            tts?.shutdown()
        } catch (_: Exception) {
        }
        tts = null
    }
}

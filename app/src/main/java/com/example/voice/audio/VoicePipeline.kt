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
import com.example.core.diagnostics.DiagnosticEventType
import com.example.core.diagnostics.DiagnosticSeverity
import com.example.core.diagnostics.HumeraDiagnosticsLogger
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

private const val TAG = "HumeraVoice"

enum class VoiceControlCommand {
    STOP_LISTENING,
    BE_QUIET,
    CANCEL_EVERYTHING,
    SLEEP_MODE,
    WAKE_UP
}

enum class ListeningMode {
    IDLE,
    WAKE_WORD_STANDBY,
    COMMAND_CAPTURE
}

data class WakeDetectionResult(
    val detected: Boolean,
    val matchedPhrase: String = "",
    val trailingCommand: String = ""
)

class WakeWordEngine {

    companion object {
        val SUPPORTED_WAKE_PHRASES = listOf(
            "Humera",
            "Hey Humera",
            "Okay Humera",
            "Hey Jarvis",
            "Okay Jarvis"
        )
    }

    private val lastTriggerTimestampMs = AtomicLong(0L)
    private val debounceWindowMs = 1500L

    fun detectControlCommand(transcript: String): VoiceControlCommand? {
        val norm = normalize(transcript)
        return when {
            norm.contains("stop listening") || norm.contains("sunna band") || norm.contains("শোনা বন্ধ") ->
                VoiceControlCommand.STOP_LISTENING
            norm.contains("be quiet") || norm.contains("chup raho") || norm.contains("shant") || norm.contains("চুপ") ->
                VoiceControlCommand.BE_QUIET
            norm.contains("cancel everything") || norm.contains("sab cancel") || norm.contains("সব বাতিল") ->
                VoiceControlCommand.CANCEL_EVERYTHING
            norm.contains("humera sleep") || norm.contains("jarvis sleep") ->
                VoiceControlCommand.SLEEP_MODE
            norm.contains("humera wake up") || norm.contains("jarvis wake up") ->
                VoiceControlCommand.WAKE_UP
            else -> null
        }
    }

    /**
     * Evaluates whether a transcript contains the configured wake phrase with configurable sensitivity,
     * Hindi/Bengali/English/Hinglish support, and debounce protection against duplicate activations.
     */
    fun evaluateWakePhrase(
        transcript: String,
        configuredPhrase: String,
        sensitivity: Float,
        nowMs: Long = System.currentTimeMillis(),
        applyDebounce: Boolean = true
    ): WakeDetectionResult {
        val normText = normalize(transcript)
        val normPhrase = normalize(configuredPhrase)
        if (normText.isEmpty() || normPhrase.isEmpty()) {
            return WakeDetectionResult(false)
        }

        if (applyDebounce) {
            val prev = lastTriggerTimestampMs.get()
            if (prev > 0L && (nowMs - prev) < debounceWindowMs) {
                return WakeDetectionResult(false)
            }
        }

        val candidates = buildCandidatePhrases(normPhrase, sensitivity)
        val matched = candidates.firstOrNull { candidate ->
            matchesAsPhrase(normText, candidate)
        } ?: return WakeDetectionResult(false)

        if (applyDebounce) {
            lastTriggerTimestampMs.set(nowMs)
        }

        val trailing = extractTrailingCommand(transcript, matched)
        return WakeDetectionResult(
            detected = true,
            matchedPhrase = matched,
            trailingCommand = trailing
        )
    }

    fun matchesWakePhrase(transcript: String, configuredPhrase: String, sensitivity: Float): Boolean {
        return evaluateWakePhrase(
            transcript = transcript,
            configuredPhrase = configuredPhrase,
            sensitivity = sensitivity,
            applyDebounce = false
        ).detected
    }

    fun stripWakePhrase(transcript: String, configuredPhrase: String): String {
        val candidates = buildCandidatePhrases(normalize(configuredPhrase), sensitivity = 0.85f)
        var result = transcript.trim()
        for (candidate in candidates) {
            val regex = Regex("(?i)^\\s*${Regex.escape(candidate)}(?:\\s+|[,:\\-]+|$)")
            val stripped = result.replace(regex, "").trim()
            if (stripped != result) {
                result = stripped
                break
            }
        }
        return result
    }

    fun resetDebounce() {
        lastTriggerTimestampMs.set(0L)
    }

    private fun buildCandidatePhrases(normPhrase: String, sensitivity: Float): List<String> {
        val base = mutableListOf(normPhrase)
        if (normPhrase.contains("okay ")) {
            base.add(normPhrase.replace("okay ", "ok "))
        } else if (normPhrase.contains("ok ")) {
            base.add(normPhrase.replace("ok ", "okay "))
        }

        if (normPhrase.contains("humera") || normPhrase.contains("हुमेरा") || normPhrase.contains("হিউমেরা")) {
            base.addAll(
                listOf(
                    "hey humera",
                    "okay humera",
                    "ok humera",
                    "humera",
                    "हे हुमेरा",
                    "ओके हुमेरा",
                    "हुमेरा",
                    "হে হিউমেরা",
                    "হিউমেরা"
                )
            )
            if (sensitivity >= 0.65f) {
                base.addAll(listOf("homera", "umera", "humaira", "hey humaira"))
            }
        } else if (normPhrase.contains("jarvis") || normPhrase.contains("जार्विस")) {
            base.addAll(
                listOf(
                    "hey jarvis",
                    "okay jarvis",
                    "ok jarvis",
                    "जार्विस"
                )
            )
            if (sensitivity >= 0.65f) {
                base.addAll(listOf("jarvis", "hey jarvish"))
            }
        }

        // Longer phrases first so "hey humera" matches before "humera"
        return base.distinct().sortedByDescending { it.length }
    }

    private fun matchesAsPhrase(normText: String, phrase: String): Boolean {
        val boundaryRegex = Regex("(^|\\s)${Regex.escape(phrase)}(\\s|$)")
        return boundaryRegex.containsMatchIn(normText)
    }

    private fun extractTrailingCommand(raw: String, matchedLower: String): String {
        val idx = raw.lowercase().indexOf(matchedLower)
        if (idx < 0) return ""
        return raw.substring(idx + matchedLower.length).trim().trimStart(',', ':', '-', ' ')
    }

    private fun normalize(text: String): String {
        return text.lowercase()
            .replace(Regex("[^a-z0-9\\u0900-\\u097F\\u0980-\\u09FF\\s]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
    }
}

interface SpeechSessionController {
    val isListening: StateFlow<Boolean>
    val listeningMode: StateFlow<ListeningMode>
    val partialText: StateFlow<String>
    val audioLevel: StateFlow<Float>
    fun stopListening()
}

/**
 * Thin adapter over Android's [SpeechRecognizer] so production code uses the real system service
 * while Robolectric/JVM unit tests can deterministically inject ERROR_CLIENT, ERROR_AUDIO,
 * ERROR_RECOGNIZER_BUSY, ERROR_NO_MATCH, and verify full session teardown and recovery.
 */
interface SpeechRecognizerAdapter {
    fun setRecognitionListener(listener: RecognitionListener)
    fun startListening(intent: Intent)
    fun cancel()
    fun destroy()
}

interface SpeechRecognizerAdapterFactory {
    fun isRecognitionAvailable(context: Context): Boolean
    fun create(context: Context): SpeechRecognizerAdapter
}

object DefaultSpeechRecognizerAdapterFactory : SpeechRecognizerAdapterFactory {
    override fun isRecognitionAvailable(context: Context): Boolean =
        SpeechRecognizer.isRecognitionAvailable(context)

    override fun create(context: Context): SpeechRecognizerAdapter {
        val recognizer = SpeechRecognizer.createSpeechRecognizer(context)
        return object : SpeechRecognizerAdapter {
            override fun setRecognitionListener(listener: RecognitionListener) {
                recognizer.setRecognitionListener(listener)
            }

            override fun startListening(intent: Intent) {
                recognizer.startListening(intent)
            }

            override fun cancel() {
                recognizer.cancel()
            }

            override fun destroy() {
                recognizer.destroy()
            }
        }
    }
}

class HumeraSpeechEngine(
    private val context: Context,
    private val recognizerFactory: SpeechRecognizerAdapterFactory = DefaultSpeechRecognizerAdapterFactory,
    private val mainHandler: Handler = Handler(Looper.getMainLooper()),
    private val commandTimeoutMs: Long = 14_000L,
    private val commandRetryDelayMs: Long = 320L
) : SpeechSessionController {

    companion object {
        private const val MAX_COMMAND_CLIENT_RETRIES = 1
        private const val MAX_STANDBY_CONSECUTIVE_ERRORS = 6
    }

    private var speechRecognizer: SpeechRecognizerAdapter? = null
    private val sessionActive = AtomicBoolean(false)
    private val sessionToken = AtomicLong(0L)
    private val consecutiveErrors = AtomicInteger(0)
    private var pendingRetryRunnable: Runnable? = null
    private var pendingTimeoutRunnable: Runnable? = null

    private val _isListening = MutableStateFlow(false)
    override val isListening: StateFlow<Boolean> = _isListening.asStateFlow()

    private val _listeningMode = MutableStateFlow(ListeningMode.IDLE)
    override val listeningMode: StateFlow<ListeningMode> = _listeningMode.asStateFlow()

    private val _partialText = MutableStateFlow("")
    override val partialText: StateFlow<String> = _partialText.asStateFlow()

    private val _audioLevel = MutableStateFlow(0f)
    override val audioLevel: StateFlow<Float> = _audioLevel.asStateFlow()

    private val _lastErrorCode = MutableStateFlow<Int?>(null)
    val lastErrorCode: StateFlow<Int?> = _lastErrorCode.asStateFlow()

    val isSessionActive: Boolean
        get() = sessionActive.get()

    fun isRecognitionAvailable(): Boolean = recognizerFactory.isRecognitionAvailable(context)

    /**
     * Starts active command recognition. Enforces a single active microphone session;
     * tears down any previous recognizer cleanly before creating a fresh instance.
     */
    fun startCommandListening(
        languageSetting: String,
        onPartial: (String) -> Unit,
        onFinalResult: (String) -> Unit,
        onError: (String) -> Unit
    ) {
        consecutiveErrors.set(0)
        startSessionInternal(
            mode = ListeningMode.COMMAND_CAPTURE,
            languageSetting = languageSetting,
            onPartial = onPartial,
            onFinalResult = onFinalResult,
            onError = onError,
            commandRetryAttempt = 0
        )
    }

    /**
     * Starts foreground-eligible wake-word standby listening (distinct from full command capture).
     * Automatically recovers with bounded exponential backoff on transient errors while active.
     */
    fun startWakeStandby(
        languageSetting: String,
        onHeardTranscript: (String) -> Unit,
        onFatalError: (String) -> Unit
    ) {
        consecutiveErrors.set(0)
        startSessionInternal(
            mode = ListeningMode.WAKE_WORD_STANDBY,
            languageSetting = languageSetting,
            onPartial = onHeardTranscript,
            onFinalResult = onHeardTranscript,
            onError = onFatalError,
            commandRetryAttempt = 0
        )
    }

    private fun startSessionInternal(
        mode: ListeningMode,
        languageSetting: String,
        onPartial: (String) -> Unit,
        onFinalResult: (String) -> Unit,
        onError: (String) -> Unit,
        commandRetryAttempt: Int
    ) {
        val myToken = sessionToken.incrementAndGet()
        runOnMain {
            cancelPendingTimersInternal()

            if (!recognizerFactory.isRecognitionAvailable(context)) {
                resetSessionStateLocked()
                val msg = "Android Speech Recognition service is not available on this device."
                HumeraDiagnosticsLogger.log(
                    DiagnosticEventType.RECOGNITION_ERROR,
                    msg,
                    DiagnosticSeverity.ERROR
                )
                onError(msg)
                return@runOnMain
            }

            // Guarantee single microphone session by tearing down any existing recognizer first
            destroyRecognizerInternal()
            sessionActive.set(true)
            _listeningMode.value = mode
            _partialText.value = ""
            _lastErrorCode.value = null

            try {
                val recognizer = recognizerFactory.create(context)
                speechRecognizer = recognizer

                recognizer.setRecognitionListener(object : RecognitionListener {
                    override fun onReadyForSpeech(params: Bundle?) {
                        if (sessionToken.get() != myToken) return
                        consecutiveErrors.set(0)
                        _isListening.value = true
                        HumeraDiagnosticsLogger.log(
                            DiagnosticEventType.SPEECH_RECOGNIZER_STARTED,
                            "SpeechRecognizer ready (${mode.name})",
                            metadata = mapOf("lang" to languageSetting, "retry" to commandRetryAttempt.toString())
                        )
                    }

                    override fun onBeginningOfSpeech() {
                        if (sessionToken.get() != myToken) return
                        _isListening.value = true
                    }

                    override fun onRmsChanged(rmsdB: Float) {
                        if (sessionToken.get() != myToken) return
                        val normalized = ((rmsdB + 2f) / 12f).coerceIn(0f, 1f)
                        _audioLevel.value = normalized
                    }

                    override fun onBufferReceived(buffer: ByteArray?) = Unit

                    override fun onEndOfSpeech() {
                        if (sessionToken.get() != myToken) return
                        _isListening.value = false
                        _audioLevel.value = 0f
                    }

                    override fun onError(error: Int) {
                        if (sessionToken.get() != myToken) return
                        cancelPendingTimersInternal()
                        _isListening.value = false
                        _audioLevel.value = 0f
                        _lastErrorCode.value = error

                        val errorName = errorCodeName(error)
                        val mappedMsg = mapSpeechError(error)
                        HumeraDiagnosticsLogger.log(
                            DiagnosticEventType.RECOGNITION_ERROR,
                            "$errorName ($error) in ${mode.name}: $mappedMsg",
                            severity = if (error == SpeechRecognizer.ERROR_NO_MATCH || error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT) {
                                DiagnosticSeverity.WARN
                            } else {
                                DiagnosticSeverity.ERROR
                            },
                            metadata = mapOf(
                                "errorCode" to error.toString(),
                                "mode" to mode.name,
                                "attempt" to commandRetryAttempt.toString()
                            )
                        )

                        // Always tear down the failed recognizer immediately so mic & binder resources are released
                        destroyRecognizerInternal()

                        // CRITICAL FIX: Never return early on ERROR_CLIENT without resetting state or recovering!
                        if (mode == ListeningMode.COMMAND_CAPTURE) {
                            val retryableClientOrBusy = (error == SpeechRecognizer.ERROR_CLIENT ||
                                error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY) &&
                                commandRetryAttempt < MAX_COMMAND_CLIENT_RETRIES &&
                                sessionActive.get()

                            if (retryableClientOrBusy) {
                                val nextAttempt = commandRetryAttempt + 1
                                val backoffMs = commandRetryDelayMs * nextAttempt
                                scheduleCommandRetry(
                                    expectedToken = myToken,
                                    delayMs = backoffMs,
                                    languageSetting = languageSetting,
                                    onPartial = onPartial,
                                    onFinalResult = onFinalResult,
                                    onError = onError,
                                    nextAttempt = nextAttempt
                                )
                                return
                            }

                            // Terminal error for this capture turn: invalidate token, clear session, notify caller
                            sessionToken.incrementAndGet()
                            resetSessionStateLocked()
                            onError(mappedMsg)
                            return
                        }

                        // WAKE_WORD_STANDBY bounded exponential backoff for transient errors only
                        val isFatal = error == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS ||
                            error == SpeechRecognizer.ERROR_AUDIO
                        val isRetryableStandby = !isFatal && sessionActive.get() && (
                            error == SpeechRecognizer.ERROR_NO_MATCH ||
                                error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT ||
                                error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY ||
                                error == SpeechRecognizer.ERROR_CLIENT
                            )

                        if (isRetryableStandby) {
                            val attempt = consecutiveErrors.incrementAndGet()
                            if (attempt <= MAX_STANDBY_CONSECUTIVE_ERRORS) {
                                val backoffMs = (450L * (1L shl (attempt - 1).coerceAtMost(3))).coerceAtMost(4000L)
                                scheduleStandbyRestart(myToken, backoffMs, languageSetting, onFinalResult, onError)
                                return
                            }
                        }

                        sessionToken.incrementAndGet()
                        resetSessionStateLocked()
                        onError(mappedMsg)
                    }

                    override fun onResults(results: Bundle?) {
                        if (sessionToken.get() != myToken) return
                        cancelPendingTimersInternal()
                        _isListening.value = false
                        _audioLevel.value = 0f
                        val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        val best = matches?.firstOrNull().orEmpty().trim()
                        _partialText.value = best

                        if (mode == ListeningMode.WAKE_WORD_STANDBY) {
                            if (best.isNotEmpty()) {
                                onFinalResult(best)
                            }
                            if (sessionToken.get() == myToken && sessionActive.get()) {
                                scheduleStandbyRestart(myToken, 350L, languageSetting, onFinalResult, onError)
                            }
                        } else {
                            sessionToken.incrementAndGet()
                            resetSessionStateLocked()
                            destroyRecognizerInternal()
                            if (best.isNotEmpty()) {
                                HumeraDiagnosticsLogger.log(
                                    DiagnosticEventType.COMMAND_TRANSCRIPT,
                                    "Captured voice transcript (${best.length} chars)",
                                    metadata = mapOf("lang" to languageSetting)
                                )
                                onFinalResult(best)
                            } else {
                                onError("Could not understand speech. Tap the core or say the wake phrase to try again.")
                            }
                        }
                    }

                    override fun onPartialResults(partialResults: Bundle?) {
                        if (sessionToken.get() != myToken) return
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

                val intent = buildRecognitionIntent(mode, languageSetting)
                recognizer.startListening(intent)

                // Safety watchdog so command capture can NEVER stay permanently stuck in LISTENING
                if (mode == ListeningMode.COMMAND_CAPTURE && commandTimeoutMs > 0L) {
                    val timeoutRunnable = Runnable {
                        if (sessionToken.get() == myToken && sessionActive.get()) {
                            HumeraDiagnosticsLogger.log(
                                DiagnosticEventType.RECOGNITION_ERROR,
                                "SpeechRecognizer watchdog timeout after ${commandTimeoutMs}ms — resetting mic session",
                                DiagnosticSeverity.WARN
                            )
                            sessionToken.incrementAndGet()
                            resetSessionStateLocked()
                            destroyRecognizerInternal()
                            onError("Listening timed out. Ready again.")
                        }
                    }
                    pendingTimeoutRunnable = timeoutRunnable
                    mainHandler.postDelayed(timeoutRunnable, commandTimeoutMs)
                }
            } catch (e: Exception) {
                Log.e(TAG, "Failed to start SpeechRecognizer", e)
                sessionToken.incrementAndGet()
                resetSessionStateLocked()
                destroyRecognizerInternal()
                val msg = e.localizedMessage ?: "Failed to start voice listening."
                HumeraDiagnosticsLogger.log(
                    DiagnosticEventType.RECOGNITION_ERROR,
                    "Exception starting SpeechRecognizer: $msg",
                    DiagnosticSeverity.ERROR
                )
                onError(msg)
            }
        }
    }

    private fun buildRecognitionIntent(mode: ListeningMode, languageSetting: String): Intent {
        return Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
            putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, context.packageName)
            putExtra(
                RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS,
                if (mode == ListeningMode.WAKE_WORD_STANDBY) 1100L else 1800L
            )
            putExtra(
                RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS,
                if (mode == ListeningMode.WAKE_WORD_STANDBY) 800L else 1200L
            )
            val localeTag = when (languageSetting) {
                "Hindi" -> "hi-IN"
                "Bengali" -> "bn-IN"
                "English" -> "en-IN"
                else -> Locale.getDefault().toLanguageTag().ifBlank { "en-IN" }
            }
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, localeTag)
        }
    }

    private fun scheduleCommandRetry(
        expectedToken: Long,
        delayMs: Long,
        languageSetting: String,
        onPartial: (String) -> Unit,
        onFinalResult: (String) -> Unit,
        onError: (String) -> Unit,
        nextAttempt: Int
    ) {
        cancelPendingTimersInternal()
        val runnable = Runnable {
            if (sessionToken.get() == expectedToken && sessionActive.get()) {
                startSessionInternal(
                    mode = ListeningMode.COMMAND_CAPTURE,
                    languageSetting = languageSetting,
                    onPartial = onPartial,
                    onFinalResult = onFinalResult,
                    onError = onError,
                    commandRetryAttempt = nextAttempt
                )
            }
        }
        pendingRetryRunnable = runnable
        mainHandler.postDelayed(runnable, delayMs)
    }

    private fun scheduleStandbyRestart(
        expectedToken: Long,
        delayMs: Long,
        languageSetting: String,
        onHeardTranscript: (String) -> Unit,
        onFatalError: (String) -> Unit
    ) {
        cancelPendingTimersInternal()
        val runnable = Runnable {
            if (sessionToken.get() == expectedToken && sessionActive.get()) {
                startSessionInternal(
                    mode = ListeningMode.WAKE_WORD_STANDBY,
                    languageSetting = languageSetting,
                    onPartial = onHeardTranscript,
                    onFinalResult = onHeardTranscript,
                    onError = onFatalError,
                    commandRetryAttempt = 0
                )
            }
        }
        pendingRetryRunnable = runnable
        mainHandler.postDelayed(runnable, delayMs)
    }

    private fun cancelPendingTimersInternal() {
        pendingRetryRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingRetryRunnable = null
        pendingTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingTimeoutRunnable = null
    }

    private fun resetSessionStateLocked() {
        sessionActive.set(false)
        _isListening.value = false
        _listeningMode.value = ListeningMode.IDLE
        _audioLevel.value = 0f
    }

    private fun runOnMain(block: () -> Unit) {
        if (Looper.myLooper() == mainHandler.looper) {
            block()
        } else {
            mainHandler.post(block)
        }
    }

    fun errorCodeName(error: Int): String = when (error) {
        SpeechRecognizer.ERROR_AUDIO -> "ERROR_AUDIO"
        SpeechRecognizer.ERROR_CLIENT -> "ERROR_CLIENT"
        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "ERROR_INSUFFICIENT_PERMISSIONS"
        SpeechRecognizer.ERROR_NETWORK -> "ERROR_NETWORK"
        SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "ERROR_NETWORK_TIMEOUT"
        SpeechRecognizer.ERROR_NO_MATCH -> "ERROR_NO_MATCH"
        SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "ERROR_RECOGNIZER_BUSY"
        SpeechRecognizer.ERROR_SERVER -> "ERROR_SERVER"
        SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "ERROR_SPEECH_TIMEOUT"
        else -> "ERROR_UNKNOWN_$error"
    }

    fun mapSpeechError(error: Int): String = when (error) {
        SpeechRecognizer.ERROR_AUDIO -> "Audio recording error — microphone stream interrupted."
        SpeechRecognizer.ERROR_CLIENT -> "Speech client reset — microphone released cleanly."
        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "Microphone permission required."
        SpeechRecognizer.ERROR_NETWORK -> "Network error during speech recognition."
        SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "Speech recognition network request timed out."
        SpeechRecognizer.ERROR_NO_MATCH -> "No speech matched. Ready again."
        SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "Listening timed out due to silence."
        SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "Speech recognizer was busy. Please try again."
        SpeechRecognizer.ERROR_SERVER -> "Speech recognition server returned an error."
        else -> "Speech recognition error ($error)."
    }

    override fun stopListening() {
        sessionToken.incrementAndGet()
        sessionActive.set(false)
        runOnMain {
            cancelPendingTimersInternal()
            _isListening.value = false
            _listeningMode.value = ListeningMode.IDLE
            _audioLevel.value = 0f
            destroyRecognizerInternal()
        }
    }

    private fun destroyRecognizerInternal() {
        val current = speechRecognizer
        speechRecognizer = null
        if (current != null) {
            try {
                current.cancel()
            } catch (_: Exception) {
            }
            try {
                current.destroy()
            } catch (_: Exception) {
            }
            HumeraDiagnosticsLogger.log(
                DiagnosticEventType.MIC_RELEASED,
                "SpeechRecognizer destroyed and microphone released"
            )
        }
    }

    fun release() {
        stopListening()
    }
}

interface TtsPlaybackController {
    val isSpeaking: StateFlow<Boolean>
    val currentSessionId: Long
    fun speak(text: String, languageCode: String, speed: Float, volume: Float, flushExisting: Boolean = true): Long
    fun interruptImmediately(): Long
}

class HumeraTtsEngine(private val context: Context) : TtsPlaybackController {

    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private var tts: TextToSpeech? = null
    @Volatile
    private var isReady = false
    private val sessionCounter = AtomicLong(0L)
    private val activeUtteranceId = AtomicReference<String?>(null)
    private var focusRequest: AudioFocusRequest? = null

    private val _isSpeaking = MutableStateFlow(false)
    override val isSpeaking: StateFlow<Boolean> = _isSpeaking.asStateFlow()

    override val currentSessionId: Long
        get() = sessionCounter.get()

    private val audioFocusListener = AudioManager.OnAudioFocusChangeListener { change ->
        if (change == AudioManager.AUDIOFOCUS_LOSS || change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT) {
            interruptImmediately()
        }
    }

    init {
        tts = TextToSpeech(context.applicationContext) { status ->
            isReady = (status == TextToSpeech.SUCCESS)
            if (isReady) {
                tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(utteranceId: String?) {
                        if (utteranceId != null && utteranceId == activeUtteranceId.get()) {
                            _isSpeaking.value = true
                        }
                    }

                    override fun onDone(utteranceId: String?) {
                        if (utteranceId != null && activeUtteranceId.compareAndSet(utteranceId, null)) {
                            _isSpeaking.value = false
                            abandonAudioFocus()
                        }
                    }

                    @Deprecated("Deprecated in Java")
                    override fun onError(utteranceId: String?) {
                        if (utteranceId != null && activeUtteranceId.compareAndSet(utteranceId, null)) {
                            _isSpeaking.value = false
                            abandonAudioFocus()
                        }
                    }

                    override fun onError(utteranceId: String?, errorCode: Int) {
                        if (utteranceId != null && activeUtteranceId.compareAndSet(utteranceId, null)) {
                            _isSpeaking.value = false
                            abandonAudioFocus()
                        }
                    }

                    override fun onStop(utteranceId: String?, interrupted: Boolean) {
                        if (utteranceId != null && activeUtteranceId.compareAndSet(utteranceId, null)) {
                            _isSpeaking.value = false
                            abandonAudioFocus()
                        }
                    }
                })
            } else {
                Log.w(TAG, "TextToSpeech initialization failed with status=$status")
            }
        }
    }

    override fun speak(
        text: String,
        languageCode: String,
        speed: Float,
        volume: Float,
        flushExisting: Boolean
    ): Long {
        val cleanText = text.replace(Regex("[*_`#]"), "").trim()
        val sessionId = sessionCounter.incrementAndGet()
        if (!isReady || cleanText.isBlank()) return sessionId

        val engine = tts ?: return sessionId
        val targetLocale = when (languageCode.uppercase()) {
            "HI" -> Locale.forLanguageTag("hi-IN")
            "BN" -> Locale.forLanguageTag("bn-IN")
            else -> Locale.US
        }
        val langResult = engine.isLanguageAvailable(targetLocale)
        engine.language = if (langResult >= TextToSpeech.LANG_AVAILABLE) targetLocale else Locale.US
        engine.setSpeechRate(speed.coerceIn(0.6f, 1.8f))
        engine.setPitch(1.0f)

        val utteranceId = "humera_tts_$sessionId"
        activeUtteranceId.set(utteranceId)
        requestAudioFocus()

        val params = Bundle().apply {
            putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, volume.coerceIn(0.1f, 1.0f))
        }
        val queueMode = if (flushExisting) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD
        _isSpeaking.value = true
        val res = engine.speak(cleanText, queueMode, params, utteranceId)
        if (res != TextToSpeech.SUCCESS) {
            activeUtteranceId.compareAndSet(utteranceId, null)
            _isSpeaking.value = false
            abandonAudioFocus()
        }
        return sessionId
    }

    override fun interruptImmediately(): Long {
        val nextSession = sessionCounter.incrementAndGet()
        activeUtteranceId.set(null)
        try {
            tts?.stop()
        } catch (_: Exception) {
        }
        _isSpeaking.value = false
        abandonAudioFocus()
        return nextSession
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
                .setOnAudioFocusChangeListener(audioFocusListener)
                .build()
            focusRequest = req
            audioManager.requestAudioFocus(req)
        } else {
            @Suppress("DEPRECATION")
            audioManager.requestAudioFocus(
                audioFocusListener,
                AudioManager.STREAM_MUSIC,
                AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK
            )
        }
    }

    private fun abandonAudioFocus() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            focusRequest?.let { audioManager.abandonAudioFocusRequest(it) }
        } else {
            @Suppress("DEPRECATION")
            audioManager.abandonAudioFocus(audioFocusListener)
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

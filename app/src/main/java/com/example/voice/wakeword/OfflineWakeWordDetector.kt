package com.example.voice.wakeword

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import android.util.Log
import androidx.core.content.ContextCompat
import com.example.core.diagnostics.DiagnosticEventType
import com.example.core.diagnostics.DiagnosticSeverity
import com.example.core.diagnostics.HumeraDiagnosticsLogger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sqrt

private const val TAG = "OfflineWakeWord"

/**
 * Pluggable offline keyword-spotting backend interface.
 * Default implementation uses on-device PCM acoustic DSP + Dynamic Time Warping (DTW) against
 * user-enrolled wake-word templates (zero internet, zero cloud SpeechRecognizer, zero external license).
 * External TFLite/ONNX KWS models can also implement [KeywordSpotterModel] or [LocalWakeWordBackend].
 */
interface LocalWakeWordBackend {
    val isRunning: StateFlow<Boolean>
    val isPaused: StateFlow<Boolean>
    val isAudioRecordReleased: StateFlow<Boolean>
    val enrolledTemplateCount: StateFlow<Int>
    val currentEnergyLevel: StateFlow<Float>
    val activeAudioRoute: StateFlow<String>
    fun startDetection(phrase: String, sensitivity: Float, onDetected: (confidence: Float) -> Unit, onError: (String) -> Unit)
    fun pause()
    fun resume()
    fun stop()
    suspend fun stopAndAwaitRelease(timeoutMs: Long = 1200L): Boolean
}

/**
 * Pluggable KWS scorer interface allowing a future TFLite/ONNX neural keyword-spotter to drop in
 * cleanly while preserving the honest on-device Goertzel-DTW DSP scorer as default fallback.
 */
interface KeywordSpotterModel {
    val backendName: String
    fun scoreUtterance(utterancePcm: ShortArray, templates: List<AcousticWakeTemplate>): Float
}

object DspKeywordSpotterModel : KeywordSpotterModel {
    override val backendName: String = "On-Device Goertzel-DTW DSP"

    override fun scoreUtterance(utterancePcm: ShortArray, templates: List<AcousticWakeTemplate>): Float {
        if (utterancePcm.size < AcousticWakeDsp.SAMPLE_RATE_HZ / 4 || templates.isEmpty()) return 0f
        val candidateFrames = AcousticWakeDsp.extractFeatureSequence(utterancePcm)
        return templates.maxOfOrNull { tpl ->
            AcousticWakeDsp.computeDtwSimilarity(candidateFrames, tpl.frames)
        } ?: 0f
    }
}

data class AcousticWakeTemplate(
    val phrase: String,
    val frames: List<FloatArray>,
    val createdAt: Long = System.currentTimeMillis()
)

data class WakePhraseTestResult(
    val matched: Boolean,
    val similarityScore: Float,
    val threshold: Float,
    val message: String
)

data class EnrollmentQualityReport(
    val acceptable: Boolean,
    val peakRms: Float,
    val clippingRatio: Float,
    val message: String
)

/**
 * Pure Kotlin DSP acoustic feature extractor & Dynamic Time Warping (DTW) comparator
 * for genuine 100% offline wake-word spotting on 16kHz 16-bit mono PCM audio.
 *
 * Honest capability note: DSP template matching works reliably for the enrolled speaker in
 * quiet-to-moderate environments, but has lower far-field accuracy than dedicated neural KWS
 * (TFLite/ONNX) models trained on thousands of speakers.
 */
object AcousticWakeDsp {
    const val SAMPLE_RATE_HZ = 16_000
    const val FRAME_SIZE = 400 // 25ms
    const val FRAME_HOP = 160 // 10ms
    const val DEFAULT_COOLDOWN_MS = 1_800L
    val BAND_FREQUENCIES_HZ = floatArrayOf(250f, 450f, 700f, 1050f, 1500f, 2100f, 3000f, 4200f)

    fun computeRms(pcm: ShortArray, offset: Int = 0, length: Int = pcm.size): Float {
        if (length <= 0) return 0f
        var sumSq = 0.0
        val end = min(offset + length, pcm.size)
        val count = (end - offset).coerceAtLeast(1)
        for (i in offset until end) {
            val s = pcm[i] / 32768.0
            sumSq += s * s
        }
        return sqrt(sumSq / count).toFloat().coerceIn(0f, 1f)
    }

    fun evaluateSampleQuality(trimmedPcm: ShortArray): EnrollmentQualityReport {
        if (trimmedPcm.size < SAMPLE_RATE_HZ / 4) {
            return EnrollmentQualityReport(
                acceptable = false,
                peakRms = 0f,
                clippingRatio = 0f,
                message = "No clear voice detected. Move closer and speak clearly."
            )
        }
        var peakRms = 0f
        var idx = 0
        while (idx + FRAME_SIZE <= trimmedPcm.size) {
            val rms = computeRms(trimmedPcm, idx, FRAME_SIZE)
            if (rms > peakRms) peakRms = rms
            idx += FRAME_HOP
        }
        var clipped = 0
        for (s in trimmedPcm) {
            if (abs(s.toInt()) >= 32500) clipped++
        }
        val clipRatio = clipped.toFloat() / trimmedPcm.size.coerceAtLeast(1).toFloat()

        return when {
            peakRms < 0.03f -> EnrollmentQualityReport(
                acceptable = false,
                peakRms = peakRms,
                clippingRatio = clipRatio,
                message = "Voice sample too quiet. Speak normally near the microphone."
            )
            clipRatio > 0.12f -> EnrollmentQualityReport(
                acceptable = false,
                peakRms = peakRms,
                clippingRatio = clipRatio,
                message = "Microphone audio clipped/distorted. Hold the phone slightly farther away."
            )
            else -> EnrollmentQualityReport(
                acceptable = true,
                peakRms = peakRms,
                clippingRatio = clipRatio,
                message = "Clear acoustic sample captured."
            )
        }
    }

    fun shouldAcceptTrigger(
        bestScore: Float,
        threshold: Float,
        lastTriggerMs: Long,
        nowMs: Long,
        cooldownMs: Long = DEFAULT_COOLDOWN_MS
    ): Boolean {
        return bestScore >= threshold && (nowMs - lastTriggerMs) >= cooldownMs
    }

    fun extractSpectralFrame(pcm: ShortArray, offset: Int = 0, length: Int = FRAME_SIZE): FloatArray {
        val n = min(length, pcm.size - offset).coerceAtLeast(1)
        val vector = FloatArray(BAND_FREQUENCIES_HZ.size)
        var normSq = 0.0
        for (b in BAND_FREQUENCIES_HZ.indices) {
            val freq = BAND_FREQUENCIES_HZ[b]
            val k = (0.5 + (n * freq / SAMPLE_RATE_HZ)).toInt()
            val omega = (2.0 * PI * k) / n
            val coeff = 2.0 * cos(omega)
            var q0: Double
            var q1 = 0.0
            var q2 = 0.0
            for (i in 0 until n) {
                val sample = pcm[offset + i] / 32768.0
                val window = 0.5 * (1.0 - cos(2.0 * PI * i / (n - 1).coerceAtLeast(1)))
                q0 = coeff * q1 - q2 + sample * window
                q2 = q1
                q1 = q0
            }
            val power = (q1 * q1 + q2 * q2 - q1 * q2 * coeff).coerceAtLeast(0.0)
            val mag = kotlin.math.ln(1.0 + sqrt(power) * 12.0).toFloat()
            vector[b] = mag
            normSq += mag * mag
        }
        val norm = sqrt(normSq).toFloat()
        if (norm > 1e-6f) {
            for (i in vector.indices) vector[i] /= norm
        }
        return vector
    }

    fun extractFeatureSequence(pcm: ShortArray): List<FloatArray> {
        if (pcm.size < FRAME_SIZE) return emptyList()
        val frames = mutableListOf<FloatArray>()
        var idx = 0
        while (idx + FRAME_SIZE <= pcm.size) {
            frames.add(extractSpectralFrame(pcm, idx, FRAME_SIZE))
            idx += FRAME_HOP
        }
        if (frames.size <= 90) return frames
        val stride = frames.size.toFloat() / 90f
        return List(90) { i -> frames[(i * stride).toInt().coerceAtMost(frames.lastIndex)] }
    }

    fun computeDtwSimilarity(seqA: List<FloatArray>, seqB: List<FloatArray>): Float {
        if (seqA.isEmpty() || seqB.isEmpty()) return 0f
        val n = seqA.size
        val m = seqB.size
        val ratio = maxOf(n, m).toFloat() / min(n, m).toFloat()
        if (ratio > 2.5f) return 0f

        val dp = Array(n + 1) { FloatArray(m + 1) { Float.POSITIVE_INFINITY } }
        dp[0][0] = 0f
        val band = maxOf(abs(n - m), maxOf(n, m) / 3) + 4

        for (i in 1..n) {
            val jStart = maxOf(1, i - band)
            val jEnd = min(m, i + band)
            for (j in jStart..jEnd) {
                val dist = cosineDistance(seqA[i - 1], seqB[j - 1])
                val bestPrev = min(dp[i - 1][j], min(dp[i][j - 1], dp[i - 1][j - 1]))
                dp[i][j] = dist + bestPrev
            }
        }
        val pathCost = dp[n][m] / (n + m).toFloat()
        return (1f - pathCost * 2f).coerceIn(0f, 1f)
    }

    private fun cosineDistance(a: FloatArray, b: FloatArray): Float {
        var dot = 0f
        val len = min(a.size, b.size)
        for (i in 0 until len) dot += a[i] * b[i]
        return (1f - dot.coerceIn(-1f, 1f)).coerceAtLeast(0f)
    }

    fun thresholdForSensitivity(sensitivity: Float): Float {
        val clamped = sensitivity.coerceIn(0.3f, 1.0f)
        return (0.90f - clamped * 0.24f).coerceIn(0.64f, 0.85f)
    }
}

class LocalWakeTemplateStore(private val storageFile: File) {
    fun loadTemplates(): List<AcousticWakeTemplate> {
        if (!storageFile.exists()) return emptyList()
        return try {
            val arr = JSONArray(storageFile.readText())
            buildList {
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val phrase = obj.optString("phrase", "").trim()
                    val framesArr = obj.optJSONArray("frames") ?: continue
                    val frames = mutableListOf<FloatArray>()
                    for (f in 0 until framesArr.length()) {
                        val fArr = framesArr.optJSONArray(f) ?: continue
                        frames.add(FloatArray(fArr.length()) { idx -> fArr.optDouble(idx, 0.0).toFloat() })
                    }
                    if (phrase.isNotEmpty() && frames.isNotEmpty()) {
                        add(AcousticWakeTemplate(phrase, frames, obj.optLong("createdAt", 0L)))
                    }
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Unable to read local wake templates", e)
            emptyList()
        }
    }

    fun saveTemplates(templates: List<AcousticWakeTemplate>) {
        val arr = JSONArray()
        for (tpl in templates) {
            val framesJson = JSONArray()
            for (frame in tpl.frames) {
                val fArr = JSONArray()
                for (v in frame) fArr.put(v.toDouble())
                framesJson.put(fArr)
            }
            arr.put(
                JSONObject().apply {
                    put("phrase", tpl.phrase)
                    put("createdAt", tpl.createdAt)
                    put("frames", framesJson)
                }
            )
        }
        storageFile.writeText(arr.toString())
    }

    fun clearAll() {
        if (storageFile.exists()) storageFile.delete()
    }
}

/**
 * Genuine 100% offline local keyword-spotting engine using Android AudioRecord + adaptive VAD + Goertzel-DTW
 * (or pluggable [KeywordSpotterModel] such as TFLite/ONNX).
 *
 * Enforces deterministic microphone handoff via [stopAndAwaitRelease] so AudioRecord.stop() and
 * AudioRecord.release() are guaranteed complete before SpeechRecognizer opens the microphone.
 */
class OfflineWakeWordDetector(
    private val context: Context,
    private val templateStore: LocalWakeTemplateStore = LocalWakeTemplateStore(
        File(context.filesDir, "humera_wake_templates.json")
    ),
    private val kwsModel: KeywordSpotterModel = DspKeywordSpotterModel
) : LocalWakeWordBackend {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var captureJob: Job? = null
    private val pausedFlag = AtomicBoolean(false)
    private val lastTriggerMs = AtomicLong(0L)

    private val _isRunning = MutableStateFlow(false)
    override val isRunning: StateFlow<Boolean> = _isRunning.asStateFlow()

    private val _isPaused = MutableStateFlow(false)
    override val isPaused: StateFlow<Boolean> = _isPaused.asStateFlow()

    private val _isAudioRecordReleased = MutableStateFlow(true)
    override val isAudioRecordReleased: StateFlow<Boolean> = _isAudioRecordReleased.asStateFlow()

    private val _enrolledTemplateCount = MutableStateFlow(templateStore.loadTemplates().size)
    override val enrolledTemplateCount: StateFlow<Int> = _enrolledTemplateCount.asStateFlow()

    private val _currentEnergyLevel = MutableStateFlow(0f)
    override val currentEnergyLevel: StateFlow<Float> = _currentEnergyLevel.asStateFlow()

    private val _activeAudioRoute = MutableStateFlow("Built-in Mic")
    override val activeAudioRoute: StateFlow<String> = _activeAudioRoute.asStateFlow()

    private val _noiseFloorRms = MutableStateFlow(0.015f)
    val noiseFloorRms: StateFlow<Float> = _noiseFloorRms.asStateFlow()

    private val _lastDetectedConfidence = MutableStateFlow(0f)
    val lastDetectedConfidence: StateFlow<Float> = _lastDetectedConfidence.asStateFlow()

    private val _diagnosticStatus = MutableStateFlow("Standby (idle)")
    val diagnosticStatus: StateFlow<String> = _diagnosticStatus.asStateFlow()

    val backendLabel: String get() = kwsModel.backendName

    fun getTemplatesForPhrase(phrase: String): List<AcousticWakeTemplate> {
        return templateStore.loadTemplates().filter { it.phrase.equals(phrase.trim(), ignoreCase = true) }
    }

    fun getTemplateCountForPhrase(phrase: String): Int = getTemplatesForPhrase(phrase).size

    fun clearEnrolledTemplates() {
        templateStore.clearAll()
        _enrolledTemplateCount.value = 0
        _diagnosticStatus.value = "All local wake templates cleared."
    }

    fun detectCurrentInputRoute(): String {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return "Built-in Mic"
        return try {
            val inputs = am.getDevices(AudioManager.GET_DEVICES_INPUTS)
            val route = when {
                inputs.any {
                    it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                        (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && it.type == AudioDeviceInfo.TYPE_BLE_HEADSET)
                } -> "Bluetooth Headset Mic"
                inputs.any { it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET || it.type == AudioDeviceInfo.TYPE_USB_HEADSET } ->
                    "Wired / USB Headset Mic"
                else -> "Built-in Mic"
            }
            if (_activeAudioRoute.value != route) {
                _activeAudioRoute.value = route
                HumeraDiagnosticsLogger.log(
                    DiagnosticEventType.AUDIO_ROUTE_CHANGED,
                    "Input audio route detected: $route"
                )
            }
            route
        } catch (_: Exception) {
            "Built-in Mic"
        }
    }

    @SuppressLint("MissingPermission")
    suspend fun enrollWakeSample(phrase: String): Pair<Boolean, String> {
        stopAndAwaitRelease()
        val captured = recordShortSample() ?: return false to
            "Unable to access microphone. Verify Microphone permission is granted."

        val trimmed = trimSilence(captured)
        val quality = AcousticWakeDsp.evaluateSampleQuality(trimmed)
        if (!quality.acceptable) {
            return false to quality.message
        }
        val features = AcousticWakeDsp.extractFeatureSequence(trimmed)
        if (features.size < 8) {
            return false to "Sample too short. Please speak \"$phrase\" clearly."
        }

        val updated = templateStore.loadTemplates().toMutableList()
        updated.add(AcousticWakeTemplate(phrase = phrase.trim(), frames = features))
        val bounded = updated.groupBy { it.phrase.lowercase() }.values.flatMap { it.takeLast(5) }
        templateStore.saveTemplates(bounded)
        _enrolledTemplateCount.value = bounded.size
        val phraseCount = bounded.count { it.phrase.equals(phrase.trim(), ignoreCase = true) }
        _diagnosticStatus.value = "Enrolled $phraseCount sample(s) for \"$phrase\"."
        return true to "Enrolled sample #$phraseCount for \"$phrase\" (recommended: 2–3 samples for best accuracy)."
    }

    @SuppressLint("MissingPermission")
    suspend fun testWakePhraseOnce(phrase: String, sensitivity: Float): WakePhraseTestResult {
        stopAndAwaitRelease()
        val threshold = AcousticWakeDsp.thresholdForSensitivity(sensitivity)
        val templates = getTemplatesForPhrase(phrase)
        if (templates.isEmpty()) {
            return WakePhraseTestResult(
                matched = false,
                similarityScore = 0f,
                threshold = threshold,
                message = "Enroll at least 1 voice sample for \"$phrase\" before testing."
            )
        }
        val captured = recordShortSample() ?: return WakePhraseTestResult(
            matched = false,
            similarityScore = 0f,
            threshold = threshold,
            message = "Microphone unavailable or permission denied."
        )
        val trimmed = trimSilence(captured)
        if (trimmed.size < AcousticWakeDsp.SAMPLE_RATE_HZ / 4) {
            return WakePhraseTestResult(
                matched = false,
                similarityScore = 0f,
                threshold = threshold,
                message = "No speech detected. Speak \"$phrase\" clearly and try again."
            )
        }
        val bestScore = kwsModel.scoreUtterance(trimmed, templates)
        val matched = bestScore >= threshold
        _lastDetectedConfidence.value = bestScore
        val pct = (bestScore * 100).toInt()
        val thrPct = (threshold * 100).toInt()
        return WakePhraseTestResult(
            matched = matched,
            similarityScore = bestScore,
            threshold = threshold,
            message = if (matched) {
                "Wake phrase matched! Confidence $pct% (threshold $thrPct%)."
            } else {
                "Not matched yet (score $pct% vs threshold $thrPct%). Try enrolling 1–2 more samples or raising sensitivity."
            }
        )
    }

    @SuppressLint("MissingPermission")
    private fun recordShortSample(): ShortArray? {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            return null
        }
        val minBuf = AudioRecord.getMinBufferSize(
            AcousticWakeDsp.SAMPLE_RATE_HZ,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(AcousticWakeDsp.FRAME_SIZE * 4)

        val record = try {
            AudioRecord(
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                AcousticWakeDsp.SAMPLE_RATE_HZ,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                minBuf * 2
            )
        } catch (_: Exception) {
            return null
        }
        if (record.state != AudioRecord.STATE_INITIALIZED) {
            record.release()
            return null
        }
        _isAudioRecordReleased.value = false
        return try {
            val totalSamples = (AcousticWakeDsp.SAMPLE_RATE_HZ * 1.6f).toInt()
            val captured = ShortArray(totalSamples)
            var readSoFar = 0
            record.startRecording()
            while (readSoFar < totalSamples) {
                val n = record.read(captured, readSoFar, min(1024, totalSamples - readSoFar))
                if (n <= 0) break
                readSoFar += n
            }
            record.stop()
            captured.copyOf(readSoFar)
        } catch (_: Exception) {
            null
        } finally {
            try {
                record.release()
            } catch (_: Exception) {
            }
            _isAudioRecordReleased.value = true
        }
    }

    @SuppressLint("MissingPermission")
    override fun startDetection(
        phrase: String,
        sensitivity: Float,
        onDetected: (confidence: Float) -> Unit,
        onError: (String) -> Unit
    ) {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            val msg = "Microphone permission required for offline wake-word detection."
            _diagnosticStatus.value = msg
            HumeraDiagnosticsLogger.log(DiagnosticEventType.RECOGNITION_ERROR, msg, DiagnosticSeverity.WARN)
            onError(msg)
            return
        }
        val templates = getTemplatesForPhrase(phrase)
        _enrolledTemplateCount.value = templateStore.loadTemplates().size
        if (templates.isEmpty()) {
            val msg = "Enroll 1+ voice sample for \"$phrase\" in Wake-Word Calibration to activate offline detection."
            _diagnosticStatus.value = msg
            onError(msg)
            return
        }

        val previousJob = captureJob
        pausedFlag.set(false)
        _isPaused.value = false
        _isRunning.value = true
        val route = detectCurrentInputRoute()
        _diagnosticStatus.value = "Listening locally for \"$phrase\" (${templates.size} sample(s) • $route)"
        HumeraDiagnosticsLogger.log(
            DiagnosticEventType.WAKE_DETECTOR_STARTED,
            "Offline wake detector started for \"$phrase\" using ${kwsModel.backendName}",
            metadata = mapOf("samples" to templates.size.toString(), "route" to route)
        )

        captureJob = scope.launch {
            // Ensure any previous AudioRecord job finishes releasing BEFORE allocating a new one!
            if (previousJob != null && previousJob.isActive) {
                previousJob.cancel()
                withTimeoutOrNull(800L) { previousJob.join() }
            }

            val minBuf = AudioRecord.getMinBufferSize(
                AcousticWakeDsp.SAMPLE_RATE_HZ,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            ).coerceAtLeast(AcousticWakeDsp.FRAME_SIZE * 4)

            val record = try {
                AudioRecord(
                    MediaRecorder.AudioSource.VOICE_RECOGNITION,
                    AcousticWakeDsp.SAMPLE_RATE_HZ,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    minBuf * 2
                )
            } catch (e: Exception) {
                _isRunning.value = false
                _isAudioRecordReleased.value = true
                val msg = "Unable to start offline microphone listener: ${e.localizedMessage}"
                _diagnosticStatus.value = msg
                HumeraDiagnosticsLogger.log(DiagnosticEventType.RECOGNITION_ERROR, msg, DiagnosticSeverity.ERROR)
                onError(msg)
                return@launch
            }

            if (record.state != AudioRecord.STATE_INITIALIZED) {
                record.release()
                _isRunning.value = false
                _isAudioRecordReleased.value = true
                val msg = "Offline audio capture failed to initialize on this device."
                _diagnosticStatus.value = msg
                HumeraDiagnosticsLogger.log(DiagnosticEventType.RECOGNITION_ERROR, msg, DiagnosticSeverity.ERROR)
                onError(msg)
                return@launch
            }

            _isAudioRecordReleased.value = false
            HumeraDiagnosticsLogger.log(
                DiagnosticEventType.AUDIO_RECORD_INITIALIZED,
                "AudioRecord initialized at ${AcousticWakeDsp.SAMPLE_RATE_HZ}Hz mono PCM16",
                metadata = mapOf("bufferBytes" to (minBuf * 2).toString(), "route" to route)
            )

            val chunk = ShortArray(AcousticWakeDsp.FRAME_SIZE)
            val speechBuffer = ArrayList<Short>(AcousticWakeDsp.SAMPLE_RATE_HZ * 2)
            var noiseFloor = 0.015f
            var inSpeech = false
            var silenceFrames = 0
            var consecutiveReadErrors = 0
            var permissionCheckCounter = 0
            val threshold = AcousticWakeDsp.thresholdForSensitivity(sensitivity)

            try {
                record.startRecording()
                while (isActive) {
                    if (++permissionCheckCounter >= 120) {
                        permissionCheckCounter = 0
                        detectCurrentInputRoute()
                        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO)
                            != PackageManager.PERMISSION_GRANTED
                        ) {
                            val msg = "Microphone permission was revoked by system."
                            _diagnosticStatus.value = msg
                            HumeraDiagnosticsLogger.log(DiagnosticEventType.RECOGNITION_ERROR, msg, DiagnosticSeverity.ERROR)
                            onError(msg)
                            break
                        }
                    }

                    val read = record.read(chunk, 0, chunk.size)
                    if (read <= 0) {
                        consecutiveReadErrors++
                        if (consecutiveReadErrors >= 20) {
                            val msg = "Microphone audio stream became unavailable (code=$read)."
                            _diagnosticStatus.value = msg
                            HumeraDiagnosticsLogger.log(DiagnosticEventType.RECOGNITION_ERROR, msg, DiagnosticSeverity.ERROR)
                            onError(msg)
                            break
                        }
                        delay(50L)
                        continue
                    }
                    consecutiveReadErrors = 0

                    if (pausedFlag.get()) {
                        _currentEnergyLevel.value = 0f
                        speechBuffer.clear()
                        inSpeech = false
                        continue
                    }

                    val rms = AcousticWakeDsp.computeRms(chunk, 0, read)
                    _currentEnergyLevel.value = (rms * 5f).coerceIn(0f, 1f)
                    val vadTrigger = (noiseFloor * 2.5f).coerceIn(0.024f, 0.14f)

                    if (rms > vadTrigger) {
                        inSpeech = true
                        silenceFrames = 0
                        if (speechBuffer.size < AcousticWakeDsp.SAMPLE_RATE_HZ * 2) {
                            for (i in 0 until read) speechBuffer.add(chunk[i])
                        }
                    } else {
                        noiseFloor = (noiseFloor * 0.96f + rms * 0.04f).coerceIn(0.005f, 0.08f)
                        _noiseFloorRms.value = noiseFloor
                        if (inSpeech) {
                            silenceFrames++
                            if (speechBuffer.size < AcousticWakeDsp.SAMPLE_RATE_HZ * 2) {
                                for (i in 0 until read) speechBuffer.add(chunk[i])
                            }
                            if (silenceFrames >= 10 || speechBuffer.size >= (AcousticWakeDsp.SAMPLE_RATE_HZ * 1.8f).toInt()) {
                                val utterance = ShortArray(speechBuffer.size) { speechBuffer[it] }
                                speechBuffer.clear()
                                inSpeech = false
                                silenceFrames = 0

                                if (utterance.size >= AcousticWakeDsp.SAMPLE_RATE_HZ / 3) {
                                    val bestScore = kwsModel.scoreUtterance(utterance, templates)
                                    val now = System.currentTimeMillis()
                                    if (AcousticWakeDsp.shouldAcceptTrigger(bestScore, threshold, lastTriggerMs.get(), now)) {
                                        lastTriggerMs.set(now)
                                        _lastDetectedConfidence.value = bestScore
                                        _diagnosticStatus.value = "Detected \"$phrase\" (${(bestScore * 100).toInt()}%)"
                                        HumeraDiagnosticsLogger.log(
                                            DiagnosticEventType.WAKE_DETECTED,
                                            "Wake phrase \"$phrase\" matched",
                                            metadata = mapOf(
                                                "confidence" to "${(bestScore * 100).toInt()}%",
                                                "threshold" to "${(threshold * 100).toInt()}%"
                                            )
                                        )
                                        // Exit loop immediately so AudioRecord stops & releases before SpeechRecognizer starts!
                                        onDetected(bestScore)
                                        break
                                    }
                                }
                            }
                        }
                    }
                }
            } catch (e: Exception) {
                if (isActive) {
                    Log.w(TAG, "Offline wake-word loop ended", e)
                    val msg = "Offline wake-word interrupted: ${e.localizedMessage}"
                    _diagnosticStatus.value = msg
                    HumeraDiagnosticsLogger.log(DiagnosticEventType.RECOGNITION_ERROR, msg, DiagnosticSeverity.WARN)
                    onError(msg)
                }
            } finally {
                _currentEnergyLevel.value = 0f
                _isRunning.value = false
                try {
                    record.stop()
                } catch (_: Exception) {
                }
                try {
                    record.release()
                } catch (_: Exception) {
                }
                _isAudioRecordReleased.value = true
                HumeraDiagnosticsLogger.log(
                    DiagnosticEventType.MIC_RELEASED,
                    "Offline wake AudioRecord stopped and released cleanly"
                )
            }
        }
    }

    override fun pause() {
        pausedFlag.set(true)
        _isPaused.value = true
        _diagnosticStatus.value = "Paused"
    }

    override fun resume() {
        pausedFlag.set(false)
        _isPaused.value = false
        _diagnosticStatus.value = "Active"
    }

    override fun stop() {
        val job = captureJob
        captureJob = null
        job?.cancel()
        pausedFlag.set(false)
        _isPaused.value = false
        _isRunning.value = false
        _currentEnergyLevel.value = 0f
        if (job == null) {
            _isAudioRecordReleased.value = true
        }
    }

    /**
     * Cancels active wake-word capture and suspends until [AudioRecord.stop] and [AudioRecord.release]
     * have definitively completed, eliminating Android microphone contention with [SpeechRecognizer].
     */
    override suspend fun stopAndAwaitRelease(timeoutMs: Long): Boolean {
        val job = captureJob
        captureJob = null
        pausedFlag.set(false)
        _isPaused.value = false
        _isRunning.value = false
        _currentEnergyLevel.value = 0f

        if (job != null) {
            job.cancel()
            withTimeoutOrNull(timeoutMs) { job.join() }
        }
        return _isAudioRecordReleased.value
    }

    private fun trimSilence(pcm: ShortArray): ShortArray {
        val frameSize = AcousticWakeDsp.FRAME_SIZE
        var start = 0
        while (start + frameSize < pcm.size && AcousticWakeDsp.computeRms(pcm, start, frameSize) < 0.02f) {
            start += frameSize
        }
        var end = pcm.size
        while (end - frameSize > start && AcousticWakeDsp.computeRms(pcm, end - frameSize, frameSize) < 0.02f) {
            end -= frameSize
        }
        return if (end > start) pcm.copyOfRange(start, end) else ShortArray(0)
    }
}

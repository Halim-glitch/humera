package com.example.core.diagnostics

import android.util.Log
import com.example.core.database.SensitiveDataGuard
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

enum class DiagnosticSeverity {
    INFO,
    WARN,
    ERROR
}

enum class DiagnosticEventType(val label: String) {
    VOICE_LIFECYCLE_TRANSITION("Voice Lifecycle"),
    WAKE_DETECTOR_STARTED("Wake Detector Started"),
    AUDIO_RECORD_INITIALIZED("AudioRecord Initialized"),
    AUDIO_ROUTE_CHANGED("Audio Route"),
    WAKE_DETECTED("Wake Detected"),
    MIC_RELEASED("Mic Released"),
    SPEECH_RECOGNIZER_STARTED("SpeechRecognizer Started"),
    RECOGNITION_ERROR("Recognition Error"),
    COMMAND_TRANSCRIPT("Command Transcript"),
    AI_REQUEST_STARTED("AI Request Started"),
    AI_RESPONSE_RECEIVED("AI Response Received"),
    TTS_PROVIDER_SELECTED("TTS Provider Selected"),
    CLOUD_TTS_RESULT("Cloud TTS Result"),
    PLAYBACK_STARTED("Playback Started"),
    PLAYBACK_COMPLETED("Playback Completed"),
    WAKE_STANDBY_RESUMED("Wake Standby Resumed"),
    ACCESSIBILITY_CONTEXT_EXTRACTED("Accessibility Context"),
    SCREEN_PROJECTION_STARTED("Screen Projection Started"),
    SCREEN_FRAME_CAPTURED("Screen Frame Captured"),
    SCREEN_PROJECTION_REVOKED("Screen Projection Revoked"),
    SCREEN_CONTEXT_FUSED("Screen Context Fused"),
    AUTOMATION_ACTION_EXECUTED("Automation Action"),
    AUTOMATION_RECOVERY_ATTEMPT("UI Recovery"),
    DEVICE_LOCK_RESULT("Device Lock"),
    KEYGUARD_UNLOCK_EVENT("Keyguard Unlock"),
    LATENCY_METRIC("Stage Latency")
}

data class DiagnosticLogEntry(
    val id: Long,
    val timestampMs: Long,
    val type: DiagnosticEventType,
    val severity: DiagnosticSeverity,
    val message: String,
    val metadata: Map<String, String> = emptyMap()
)

/**
 * Production structured diagnostic logger for HUMERA AI.
 *
 * Security & privacy guarantees:
 * - Strictly redacts API keys, Bearer tokens, passwords, OTPs, PINs, and secrets before storing.
 * - Never stores raw microphone audio buffers or raw screenshot/private screen content.
 * - Keeps a bounded in-memory ring buffer exposed to Diagnostics UI and redacted export.
 */
object HumeraDiagnosticsLogger {

    private const val TAG = "HumeraDiag"
    private const val MAX_ENTRIES = 300
    private val lock = Any()
    private val ringBuffer = ArrayDeque<DiagnosticLogEntry>(MAX_ENTRIES + 8)
    private var nextId = 1L

    private val _entries = MutableStateFlow<List<DiagnosticLogEntry>>(emptyList())
    val entries: StateFlow<List<DiagnosticLogEntry>> = _entries.asStateFlow()

    private val apiKeyPattern = Regex(
        pattern = "(AIza[0-9A-Za-z_\\-]{16,}|sk-[0-9A-Za-z_\\-]{16,}|gsk_[0-9A-Za-z_\\-]{16,}|xai-[0-9A-Za-z_\\-]{16,}|ya29\\.[0-9A-Za-z_\\-.]{16,})"
    )
    private val bearerPattern = Regex("(?i)(bearer\\s+)[0-9A-Za-z._~+/\\-=]{6,}")
    private val secretAssignPattern = Regex("(?i)(api[_-]?key|token|secret|password|passwd|auth|authorization)\\s*[:=]\\s*\\S+")
    private val otpPattern = Regex("\\b\\d{4,8}\\b")

    fun log(
        type: DiagnosticEventType,
        message: String,
        severity: DiagnosticSeverity = DiagnosticSeverity.INFO,
        metadata: Map<String, String> = emptyMap()
    ): DiagnosticLogEntry {
        val safeMsg = sanitize(message)
        val safeMeta = metadata.entries.associate { (k, v) ->
            sanitizeKey(k) to sanitize(v, maxLen = 140)
        }
        val entry = synchronized(lock) {
            val item = DiagnosticLogEntry(
                id = nextId++,
                timestampMs = System.currentTimeMillis(),
                type = type,
                severity = severity,
                message = safeMsg,
                metadata = safeMeta
            )
            if (ringBuffer.size >= MAX_ENTRIES) {
                ringBuffer.removeFirst()
            }
            ringBuffer.addLast(item)
            _entries.value = ringBuffer.toList().asReversed()
            item
        }

        val logLine = "[${type.name}] $safeMsg" + if (safeMeta.isNotEmpty()) {
            " | " + safeMeta.entries.joinToString(", ") { "${it.key}=${it.value}" }
        } else ""
        try {
            when (severity) {
                DiagnosticSeverity.INFO -> Log.i(TAG, logLine)
                DiagnosticSeverity.WARN -> Log.w(TAG, logLine)
                DiagnosticSeverity.ERROR -> Log.e(TAG, logLine)
            }
        } catch (_: Throwable) {
            // Safe no-op in pure JVM tests without Android Log stubs
        }
        return entry
    }

    fun clear() {
        synchronized(lock) {
            ringBuffer.clear()
            _entries.value = emptyList()
        }
    }

    fun exportRedactedJson(): String {
        val snapshot = synchronized(lock) { ringBuffer.toList() }
        val fmt = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSSZ", Locale.US)
        val arr = JSONArray()
        for (entry in snapshot) {
            val obj = JSONObject().apply {
                put("id", entry.id)
                put("timestamp", fmt.format(Date(entry.timestampMs)))
                put("type", entry.type.name)
                put("severity", entry.severity.name)
                put("message", sanitize(entry.message))
                if (entry.metadata.isNotEmpty()) {
                    val metaObj = JSONObject()
                    entry.metadata.forEach { (k, v) -> metaObj.put(sanitizeKey(k), sanitize(v, 140)) }
                    put("metadata", metaObj)
                }
            }
            arr.put(obj)
        }
        return JSONObject().apply {
            put("app", "HUMERA AI")
            put("redacted", true)
            put("entryCount", snapshot.size)
            put("events", arr)
        }.toString(2)
    }

    fun exportRedactedText(): String {
        val snapshot = synchronized(lock) { ringBuffer.toList() }
        if (snapshot.isEmpty()) return "No diagnostic events recorded yet."
        val fmt = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)
        return snapshot.joinToString("\n") { entry ->
            val meta = if (entry.metadata.isEmpty()) "" else {
                " {" + entry.metadata.entries.joinToString(", ") { "${it.key}=${it.value}" } + "}"
            }
            "${fmt.format(Date(entry.timestampMs))} [${entry.severity.name}] ${entry.type.name}: ${entry.message}$meta"
        }
    }

    fun sanitize(raw: String, maxLen: Int = 260): String {
        if (raw.isBlank()) return ""
        var text = raw.replace('\n', ' ').replace('\r', ' ').trim()
        text = apiKeyPattern.replace(text, "[REDACTED_KEY]")
        text = bearerPattern.replace(text, "$1[REDACTED_TOKEN]")
        text = secretAssignPattern.replace(text) { m -> "${m.groupValues[1]}=[REDACTED]" }
        if (SensitiveDataGuard.containsSensitiveSecret(text)) {
            text = otpPattern.replace(text, "[REDACTED_CODE]")
            if (text.contains("password", ignoreCase = true) || text.contains("otp", ignoreCase = true) ||
                text.contains("cvv", ignoreCase = true) || text.contains("pin", ignoreCase = true)
            ) {
                return "[REDACTED_SENSITIVE_CONTENT]"
            }
        }
        return if (text.length > maxLen) text.take(maxLen - 1) + "…" else text
    }

    private fun sanitizeKey(key: String): String {
        return key.trim().replace(Regex("[^a-zA-Z0-9_\\-]"), "_").take(40)
    }
}

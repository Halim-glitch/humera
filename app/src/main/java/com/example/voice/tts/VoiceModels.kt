package com.example.voice.tts

import java.util.Locale

enum class TtsProviderType(val id: String, val displayName: String, val summary: String) {
    PREMIUM_NEURAL_VOICE(
        id = "PREMIUM_NEURAL_VOICE",
        displayName = "Premium Neural Voice (Chirp 3 HD)",
        summary = "Human-like Google Cloud Chirp 3 HD neural voices via your secure HTTPS backend proxy (zero GCP keys in APK). Never silently downgrades to robotic local TTS."
    ),
    LOCAL_DEVICE_VOICE(
        id = "LOCAL_DEVICE_VOICE",
        displayName = "Local Device Voice (Android TTS)",
        summary = "100% on-device Android System TTS using the highest-quality installed local voice pack for offline speech."
    );

    companion object {
        fun fromId(id: String?): TtsProviderType {
            return when (id?.trim()?.uppercase(Locale.ROOT)) {
                "PREMIUM_NEURAL_VOICE", "CLOUD_CHIRP3_HD" -> PREMIUM_NEURAL_VOICE
                "LOCAL_DEVICE_VOICE", "ANDROID_SYSTEM_TTS", "AUTO_NEURAL_WITH_FALLBACK" -> LOCAL_DEVICE_VOICE
                else -> LOCAL_DEVICE_VOICE
            }
        }
    }
}

enum class VoiceGender(val id: String, val displayName: String) {
    FEMALE("FEMALE", "Female"),
    MALE("MALE", "Male"),
    NEUTRAL("NEUTRAL", "Neutral"),
    UNKNOWN("UNKNOWN", "Unspecified");

    companion object {
        fun fromId(id: String?): VoiceGender {
            return entries.firstOrNull { it.id.equals(id, ignoreCase = true) } ?: FEMALE
        }
    }
}

enum class VoiceQualityTier(val label: String, val rank: Int) {
    CHIRP3_HD_NEURAL("Chirp 3 HD Neural", 4),
    SYSTEM_HIGH_QUALITY("Local High Quality", 3),
    SYSTEM_STANDARD("Local Standard", 2),
    UNAVAILABLE("Unavailable", 0)
}

/**
 * Capability matrix for each voice so Humera NEVER sends unsupported SSML, pitch, or rate
 * controls to neural voices such as Google Cloud Chirp 3 HD.
 */
data class VoiceCapabilities(
    val supportsSpeakingRate: Boolean = true,
    val supportsPitch: Boolean = true,
    val supportsSsml: Boolean = false,
    val supportsStreaming: Boolean = true,
    val capabilityNote: String = ""
) {
    companion object {
        val CHIRP3_HD = VoiceCapabilities(
            supportsSpeakingRate = false,
            supportsPitch = false,
            supportsSsml = false,
            supportsStreaming = true,
            capabilityNote = "Chirp 3 HD uses native neural prosody; pitch, SSML, and manual speaking-speed overrides are unsupported and intentionally disabled."
        )

        val ANDROID_LOCAL = VoiceCapabilities(
            supportsSpeakingRate = true,
            supportsPitch = true,
            supportsSsml = false,
            supportsStreaming = false,
            capabilityNote = "Local Android TTS supports speaking speed adjustment."
        )
    }
}

data class VoiceProfile(
    val id: String,
    val displayName: String,
    val provider: TtsProviderType,
    val gender: VoiceGender,
    val localeTag: String, // e.g., hi-IN, bn-IN, en-IN, en-US
    val languageLabel: String,
    val qualityTier: VoiceQualityTier,
    val capabilities: VoiceCapabilities,
    val isInstalledLocally: Boolean,
    val isNetworkRequired: Boolean,
    val enginePackage: String = "",
    val description: String = ""
)

data class InstalledTtsEngineInfo(
    val packageName: String,
    val label: String,
    val isDefault: Boolean
)

enum class CloudTtsProxyState(val label: String) {
    NOT_CONFIGURED("Backend proxy not configured"),
    READY("Connected to HTTPS Chirp 3 HD proxy"),
    OFFLINE("Offline — proxy unreachable"),
    ERROR("Proxy error — check URL/token")
}

/**
 * Stage-by-stage synthesis, streaming, loudness, and playback telemetry captured per spoken turn.
 * TTFA is strictly measured from turn start (or AI response completion) until AudioTrack actually
 * begins outputting the first audio segment — never conflated with HTTP completion duration.
 */
data class VoiceLatencyMetrics(
    val aiResponseCompletedAtMs: Long? = null,
    val preprocessingLatencyMs: Long? = null,
    val ttsRequestStartedAtMs: Long? = null,
    val ttsFirstByteLatencyMs: Long? = null,
    val timeToFirstAudioMs: Long? = null,
    val totalSynthesisLatencyMs: Long? = null,
    val totalSpeechDurationMs: Long? = null,
    val actualProviderUsed: String = "",
    val actualVoiceUsed: String = "",
    val sampleRateHertz: Int? = null,
    val outputFormatLabel: String = "",
    val audioRouteLabel: String = "",
    val appVolumePercent: Int = 92,
    val systemMediaVolumePercent: Int? = null,
    val streamingUsed: Boolean = false,
    val inputRmsDbfs: Float? = null,
    val outputRmsDbfs: Float? = null,
    val appliedGainDb: Float? = null,
    val clippingRatio: Float? = null,
    val chunkCount: Int = 0,
    val playbackSucceeded: Boolean = false,
    val interrupted: Boolean = false,
    val errorMessage: String? = null
)

data class VoiceRuntimeStatus(
    val activeProvider: TtsProviderType = TtsProviderType.LOCAL_DEVICE_VOICE,
    val activeVoiceId: String = "",
    val activeVoiceName: String = "Initializing voice engine...",
    val activeVoiceGender: VoiceGender = VoiceGender.FEMALE,
    val activeLanguageTag: String = "en-IN",
    val activeQualityTier: VoiceQualityTier = VoiceQualityTier.SYSTEM_STANDARD,
    val activeCapabilities: VoiceCapabilities = VoiceCapabilities.ANDROID_LOCAL,
    val cloudProxyState: CloudTtsProxyState = CloudTtsProxyState.NOT_CONFIGURED,
    val isLocalTtsReady: Boolean = false,
    val isVerifiedActive: Boolean = false,
    val isOnline: Boolean = true,
    val isSpeaking: Boolean = false,
    val isPreviewing: Boolean = false,
    val audioRouteLabel: String = "Device Speaker",
    val outputFormatLabel: String = "Not started",
    val audioTrackStateLabel: String = "IDLE",
    val systemMediaVolumePercent: Int? = null,
    val fallbackNotice: String? = null,
    val offerLocalFallbackSwitch: Boolean = false,
    val missingLanguagePacks: Set<String> = emptySet(),
    val lastError: String? = null,
    val lastMetrics: VoiceLatencyMetrics? = null
)

object VoiceSampleTexts {
    fun sampleFor(localeTag: String, voiceName: String = "Humera"): String {
        return when (localeTag.lowercase(Locale.ROOT)) {
            "hi-in", "hi" ->
                "नमस्ते, मैं हुमेरा हूँ। बताइए, आज मैं आपकी कैसे मदद कर सकती हूँ?"
            "bn-in", "bn" ->
                "নমস্কার, আমি হিউমেরা। বলুন, আজ আমি আপনাকে কীভাবে সাহায্য করতে পারি?"
            "en-us" ->
                "Hello, I'm Humera, your personal assistant. Everything is ready whenever you need me."
            else ->
                "Hello, I'm Humera, your personal AI assistant. Tell me what you'd like to get done today."
        }
    }

    val supportedLanguages: List<Pair<String, String>> = listOf(
        "en-IN" to "English (India)",
        "en-US" to "English (US)",
        "hi-IN" to "Hindi (हिन्दी)",
        "bn-IN" to "Bengali (বাংলা)"
    )

    val voiceStyles: List<String> = listOf(
        "Conversational",
        "Warm & Calm",
        "Crisp Jarvis"
    )
}

/**
 * Reliable script + lexical language detector for Hindi, Bengali, English, Hinglish, and Banglish.
 * Ensures Hindi and Bengali replies are matched to hi-IN / bn-IN voices rather than silently falling back to en-US.
 */
object VoiceLanguageDetector {

    private val hinglishWords = setOf(
        "namaste", "namaskar", "kaise", "kaisa", "kaisi", "kya", "hai", "hain", "hoon", "hun",
        "aap", "aapka", "aapki", "tum", "mera", "meri", "mere", "karo", "karna", "kholo",
        "batao", "bataiye", "madad", "dhanyawad", "shukriya", "theek", "thik", "accha", "acha",
        "nahi", "nahin", "haan", "han", "chalu", "band", "aaj", "kal", "abhi", "samay", "mausam"
    )

    private val banglishWords = setOf(
        "nomoshkar", "kemon", "achen", "acho", "ami", "apni", "tumi", "amar", "tomar", "apnar",
        "korbo", "korun", "koro", "kholo", "bolo", "bolun", "sahajyo", "dhonnobad", "bhalo",
        "valo", "ache", "nei", "ajke", "ekhon", "kothay", "keno", "ki", "hobe"
    )

    fun detectBcp47Language(
        text: String,
        preferredLanguageTag: String = "en-IN",
        autoDetectEnabled: Boolean = true
    ): String {
        val cleanPreferred = normalizeBcp47(preferredLanguageTag)
        if (!autoDetectEnabled || text.isBlank()) return cleanPreferred

        var devanagariCount = 0
        var bengaliCount = 0
        var latinCount = 0

        for (ch in text) {
            when (ch) {
                in '\u0900'..'\u097F' -> devanagariCount++
                in '\u0980'..'\u09FF' -> bengaliCount++
                in 'A'..'Z', in 'a'..'z' -> latinCount++
            }
        }

        if (devanagariCount >= 2 && devanagariCount >= bengaliCount) return "hi-IN"
        if (bengaliCount >= 2 && bengaliCount > devanagariCount) return "bn-IN"

        if (latinCount >= 4) {
            val tokens = text.lowercase(Locale.ROOT)
                .split(Regex("[^a-z]+"))
                .filter { it.length >= 2 }
            val hiHits = tokens.count { it in hinglishWords }
            val bnHits = tokens.count { it in banglishWords }
            if (hiHits >= 2 && hiHits >= bnHits) return "hi-IN"
            if (bnHits >= 2 && bnHits > hiHits) return "bn-IN"
        }

        return if (cleanPreferred.startsWith("en", ignoreCase = true)) cleanPreferred else "en-IN"
    }

    fun normalizeBcp47(input: String?): String {
        val raw = input?.trim().orEmpty()
        return when (raw.lowercase(Locale.ROOT)) {
            "hi", "hi-in", "hi_in", "hindi" -> "hi-IN"
            "bn", "bn-in", "bn_in", "bengali" -> "bn-IN"
            "en-us", "en_us" -> "en-US"
            "en", "en-in", "en_in", "english", "auto", "" -> "en-IN"
            else -> raw.replace('_', '-')
        }
    }

    fun toLocale(bcp47: String): Locale {
        return Locale.forLanguageTag(normalizeBcp47(bcp47))
    }

    fun languageLabelFor(bcp47: String): String {
        return when (normalizeBcp47(bcp47)) {
            "hi-IN" -> "Hindi (India)"
            "bn-IN" -> "Bengali (India)"
            "en-US" -> "English (US)"
            "en-IN" -> "English (India)"
            else -> bcp47
        }
    }
}

/**
 * Conversational speech preprocessor tuned for English, Hindi, Bengali, Hinglish,
 * Indian railway terminology, currency, dates, times, URLs, and technical acronyms while
 * preserving natural conversational punctuation and sentence rhythm.
 */
object NaturalSpeechPreprocessor {

    private val markdownRegex = Regex("[*`#_~>]+")
    private val markdownLinkRegex = Regex("\\[([^\\]]+)]\\([^)]+\\)")
    private val codeBlockRegex = Regex("```[\\s\\S]*?```")
    private val urlRegex = Regex("https?://\\S+")
    private val rupeeRegex = Regex("₹\\s*([0-9][0-9,]*(?:\\.[0-9]+)?)")
    private val rsRegex = Regex("\\bRs\\.?\\s*([0-9][0-9,]*(?:\\.[0-9]+)?)", RegexOption.IGNORE_CASE)
    private val dollarRegex = Regex("\\$\\s*([0-9][0-9,]*(?:\\.[0-9]+)?)")
    private val percentRegex = Regex("([0-9]+(?:\\.[0-9]+)?)%")
    private val dateSlashRegex = Regex("\\b(0?[1-9]|[12][0-9]|3[01])/(0?[1-9]|1[0-2])/((?:19|20)\\d{2})\\b")
    private val time24Regex = Regex("\\b([01]?\\d|2[0-3]):([0-5]\\d)\\b(?!\\s*[AaPp][Mm])")
    private val whitespaceRegex = Regex("\\s+")

    private val monthNamesEn = listOf(
        "January", "February", "March", "April", "May", "June",
        "July", "August", "September", "October", "November", "December"
    )

    fun cleanForNaturalSpeech(rawText: String, languageTag: String = "en-IN"): String {
        if (rawText.isBlank()) return ""
        val isEnglish = languageTag.startsWith("en", ignoreCase = true)
        val isHindi = languageTag.startsWith("hi", ignoreCase = true)
        val isBengali = languageTag.startsWith("bn", ignoreCase = true)

        var text = rawText
            .replace(codeBlockRegex, if (isEnglish) " code snippet omitted. " else " ")
            .replace(markdownLinkRegex, "$1")
            .replace(urlRegex, if (isEnglish) "web link" else "link")
            .replace(markdownRegex, " ")
            .replace("•", ", ")
            .replace("—", ", ")
            .replace("–", ", ")
            .replace(Regex("\\n{2,}"), ". ")
            .replace(Regex("(?<![.!?।,:;])\\n"), ", ")
            .replace("\n", " ")

        text = rupeeRegex.replace(text) { m ->
            val amt = m.groupValues[1].replace(",", "")
            when {
                isHindi -> "$amt रुपये"
                isBengali -> "$amt টাকা"
                else -> "$amt rupees"
            }
        }
        text = rsRegex.replace(text) { m ->
            val amt = m.groupValues[1].replace(",", "")
            when {
                isHindi -> "$amt रुपये"
                isBengali -> "$amt টাকা"
                else -> "$amt rupees"
            }
        }
        text = dollarRegex.replace(text) { m ->
            val amt = m.groupValues[1].replace(",", "")
            "$amt dollars"
        }
        text = percentRegex.replace(text) { m ->
            val pct = m.groupValues[1]
            when {
                isHindi -> "$pct प्रतिशत"
                isBengali -> "$pct শতাংশ"
                else -> "$pct percent"
            }
        }

        // Format DD/MM/YYYY dates naturally
        text = dateSlashRegex.replace(text) { m ->
            val day = m.groupValues[1].toIntOrNull() ?: return@replace m.value
            val monthIdx = (m.groupValues[2].toIntOrNull() ?: return@replace m.value) - 1
            val year = m.groupValues[3]
            if (monthIdx in monthNamesEn.indices) "$day ${monthNamesEn[monthIdx]} $year" else m.value
        }

        // Format 24-hour times like 14:30 -> "2 30 PM" in English
        if (isEnglish) {
            text = time24Regex.replace(text) { m ->
                val hour24 = m.groupValues[1].toIntOrNull() ?: return@replace m.value
                val minute = m.groupValues[2]
                val period = if (hour24 >= 12) "PM" else "AM"
                val hour12 = when {
                    hour24 == 0 -> 12
                    hour24 > 12 -> hour24 - 12
                    else -> hour24
                }
                if (minute == "00") "$hour12 $period" else "$hour12 $minute $period"
            }
        }

        // Indian railway terminology (useful across EN, HI, Hinglish, and BN prompts)
        text = text
            .replace(Regex("\\bPNR\\b"), "P N R")
            .replace(Regex("\\bIRCTC\\b"), "I R C T C")
            .replace(Regex("\\bPF\\s*#?\\s*(\\d+)\\b", RegexOption.IGNORE_CASE), "Platform $1")
            .replace(Regex("\\bJN\\.?\\b"), "Junction")
            .replace(Regex("\\bEXP\\.?\\b"), "Express")
            .replace(Regex("\\b1A\\b"), "First A C")
            .replace(Regex("\\b2A\\b"), "Second A C")
            .replace(Regex("\\b3A\\b"), "Third A C")
            .replace(Regex("\\bSL\\b"), "Sleeper")
            .replace(Regex("\\bWL\\s*(\\d+)\\b"), "Waiting List $1")
            .replace(Regex("\\bRAC\\s*(\\d+)\\b"), "R A C $1")

        if (isEnglish) {
            text = text
                .replace(Regex("\\bWi-?Fi\\b", RegexOption.IGNORE_CASE), "Wi Fi")
                .replace(Regex("\\bAPI\\b"), "A P I")
                .replace(Regex("\\bTTS\\b"), "T T S")
                .replace(Regex("\\bOTP\\b"), "O T P")
                .replace(Regex("\\bPIN\\b"), "pin")
                .replace(Regex("\\bUPI\\b"), "U P I")
                .replace(Regex("\\bGB\\b"), "gigabytes")
                .replace(Regex("\\bMB\\b"), "megabytes")
                .replace(Regex("\\bkm\\b", RegexOption.IGNORE_CASE), "kilometers")
                .replace(Regex("\\bvs\\.?\\b", RegexOption.IGNORE_CASE), "versus")
                .replace(Regex("\\be\\.g\\.\\b", RegexOption.IGNORE_CASE), "for example")
                .replace(Regex("\\bi\\.e\\.\\b", RegexOption.IGNORE_CASE), "that is")
        }

        return text
            .replace(Regex("\\.\\s*\\."), ".")
            .replace(Regex(",\\s*,"), ",")
            .replace(whitespaceRegex, " ")
            .trim()
    }

    /**
     * Latency-optimized natural sentence chunker:
     * - Prioritizes a natural first sentence (capped around [firstChunkMaxChars]) so Time To First
     *   Audio (TTFA) stays fast without breaking mid-phrase.
     * - Groups subsequent sentences up to [maxChunkChars] to preserve full natural rhythm and
     *   avoid choppy fragmentation.
     * - Supports English `. ! ?` and Devanagari/Bengali `।` sentence terminators.
     * - Never drops the final sentence or duplicates chunks.
     */
    fun splitIntoSpeakableChunks(
        rawText: String,
        languageTag: String = "en-IN",
        maxChunkChars: Int = 240,
        firstChunkMaxChars: Int = 115
    ): List<String> {
        val cleaned = cleanForNaturalSpeech(rawText, languageTag)
        if (cleaned.isEmpty()) return emptyList()
        if (cleaned.length <= maxChunkChars && cleaned.length <= firstChunkMaxChars) {
            return listOf(cleaned)
        }

        val sentences = Regex("(?<=[.!?।])\\s+")
            .split(cleaned)
            .map { it.trim() }
            .filter { it.isNotEmpty() }

        if (sentences.isEmpty()) return listOf(cleaned)

        val chunks = mutableListOf<String>()
        val current = StringBuilder()

        fun activeLimit(): Int = if (chunks.isEmpty()) firstChunkMaxChars.coerceAtMost(maxChunkChars) else maxChunkChars

        fun flushCurrent() {
            val s = current.toString().trim()
            if (s.isNotEmpty()) chunks.add(s)
            current.setLength(0)
        }

        for (sentence in sentences) {
            val limit = activeLimit()
            if (sentence.length > limit) {
                flushCurrent()
                splitLongSentenceAtClauses(sentence, activeLimit(), maxChunkChars, chunks)
                continue
            }

            if (current.isNotEmpty() && current.length + 1 + sentence.length > limit) {
                flushCurrent()
            }
            if (current.isNotEmpty()) current.append(' ')
            current.append(sentence)

            // Flush immediately once we have a natural complete first sentence so TTFA starts right away
            if (chunks.isEmpty() && current.length >= 28) {
                flushCurrent()
            }
        }
        flushCurrent()

        return chunks.filter { it.isNotBlank() }
    }

    private fun splitLongSentenceAtClauses(
        sentence: String,
        firstLimit: Int,
        subsequentLimit: Int,
        out: MutableList<String>
    ) {
        val clauses = sentence.split(Regex("(?<=[,;:])\\s+"))
        val buf = StringBuilder()
        for (clause in clauses) {
            val limit = if (out.isEmpty()) firstLimit else subsequentLimit
            if (buf.isNotEmpty() && buf.length + 1 + clause.length > limit) {
                out.add(buf.toString().trim())
                buf.setLength(0)
            }
            val currentLimit = if (out.isEmpty()) firstLimit else subsequentLimit
            if (clause.length > currentLimit) {
                if (buf.isNotEmpty()) {
                    out.add(buf.toString().trim())
                    buf.setLength(0)
                }
                var start = 0
                while (start < clause.length) {
                    val segLimit = if (out.isEmpty()) firstLimit else subsequentLimit
                    val end = (start + segLimit).coerceAtMost(clause.length)
                    val cut = if (end < clause.length) {
                        clause.lastIndexOf(' ', end).takeIf { it > start + 24 } ?: end
                    } else end
                    out.add(clause.substring(start, cut).trim())
                    start = cut
                    while (start < clause.length && clause[start] == ' ') start++
                }
            } else {
                if (buf.isNotEmpty()) buf.append(' ')
                buf.append(clause)
            }
        }
        if (buf.isNotEmpty()) {
            out.add(buf.toString().trim())
        }
    }
}

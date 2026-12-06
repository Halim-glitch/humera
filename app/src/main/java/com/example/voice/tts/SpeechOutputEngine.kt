package com.example.voice.tts

import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Build
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import android.util.Log
import com.example.domain.models.HumeraSettings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

private const val TAG = "HumeraSpeechOutput"

data class VoiceSelectionDecision(
    val selectedVoice: VoiceProfile?,
    val resolvedProvider: TtsProviderType,
    val targetLanguageTag: String,
    val fallbackNotice: String?,
    val isLanguageSupported: Boolean
)

/**
 * Pure, deterministic voice selection engine (tested directly in JVM unit tests).
 *
 * Rules enforced:
 * 1. Defaults to the highest-quality natural Female voice matching the requested language.
 * 2. Honors explicit Female/Male toggle and explicit voice ID if still available & matching language.
 * 3. Invalid/missing voice ID gracefully falls back to best matching available voice.
 * 4. NEVER silently selects an English voice to read Hindi (hi-IN) or Bengali (bn-IN) text —
 *    instead flags `isLanguageSupported = false` with an actionable fallbackNotice!
 * 5. Never pretends Cloud Chirp 3 HD is active if proxy is unconfigured, offline, or returned no voices.
 */
object VoiceCatalogSelector {

    fun selectBestVoice(
        preferredProvider: TtsProviderType,
        preferredVoiceId: String,
        preferredGender: VoiceGender,
        targetLanguageTag: String,
        cloudVoices: List<VoiceProfile>,
        localVoices: List<VoiceProfile>,
        isCloudConfigured: Boolean,
        isOnline: Boolean,
        localLanguageSupportMap: Map<String, Boolean> = emptyMap()
    ): VoiceSelectionDecision {
        val targetLang = VoiceLanguageDetector.normalizeBcp47(targetLanguageTag)
        val langPrefix = targetLang.substringBefore('-').lowercase(Locale.ROOT)
        val cloudUsable = isCloudConfigured && isOnline && cloudVoices.isNotEmpty()

        val tryCloudFirst = when (preferredProvider) {
            TtsProviderType.CLOUD_CHIRP3_HD -> true
            TtsProviderType.AUTO_NEURAL_WITH_FALLBACK -> cloudUsable
            TtsProviderType.ANDROID_SYSTEM_TTS -> false
        }

        // 1. Try Cloud Chirp 3 HD voices if requested and available
        if (tryCloudFirst && cloudUsable) {
            val cloudMatch = pickFromPool(cloudVoices, preferredVoiceId, preferredGender, targetLang, langPrefix)
            if (cloudMatch != null) {
                return VoiceSelectionDecision(
                    selectedVoice = cloudMatch,
                    resolvedProvider = TtsProviderType.CLOUD_CHIRP3_HD,
                    targetLanguageTag = targetLang,
                    fallbackNotice = null,
                    isLanguageSupported = true
                )
            }
        }

        // 2. Determine honest notice if Cloud was requested but unavailable
        val cloudFallbackReason = when {
            preferredProvider == TtsProviderType.CLOUD_CHIRP3_HD && !isCloudConfigured ->
                "Cloud Chirp 3 HD backend proxy is not configured. Falling back to local Android TTS."
            preferredProvider == TtsProviderType.CLOUD_CHIRP3_HD && !isOnline ->
                "Device is offline. Falling back to local Android TTS."
            preferredProvider == TtsProviderType.CLOUD_CHIRP3_HD && cloudVoices.isEmpty() ->
                "No Cloud Chirp 3 HD voices loaded from proxy. Falling back to local Android TTS."
            else -> null
        }

        // 3. Pick best matching local Android TTS voice strictly matching the target language
        val localMatch = pickFromPool(localVoices, preferredVoiceId, preferredGender, targetLang, langPrefix)
        if (localMatch != null) {
            val notice = buildList {
                if (cloudFallbackReason != null) add(cloudFallbackReason)
                if (preferredVoiceId.isNotBlank() && localMatch.id != preferredVoiceId &&
                    cloudVoices.none { it.id == preferredVoiceId }
                ) {
                    add("Saved voice \"$preferredVoiceId\" is unavailable; using ${localMatch.displayName}.")
                }
            }.joinToString(" ").ifBlank { null }

            return VoiceSelectionDecision(
                selectedVoice = localMatch,
                resolvedProvider = TtsProviderType.ANDROID_SYSTEM_TTS,
                targetLanguageTag = targetLang,
                fallbackNotice = notice,
                isLanguageSupported = true
            )
        }

        // 4. Local voice list empty or doesn't expose individual Voice objects, check isLanguageAvailable
        val explicitlySupported = localLanguageSupportMap[targetLang]
            ?: localLanguageSupportMap[langPrefix]
            ?: false

        if (explicitlySupported) {
            return VoiceSelectionDecision(
                selectedVoice = null,
                resolvedProvider = TtsProviderType.ANDROID_SYSTEM_TTS,
                targetLanguageTag = targetLang,
                fallbackNotice = cloudFallbackReason,
                isLanguageSupported = true
            )
        }

        // 5. Never silently read Hindi or Bengali with an English voice!
        val langLabel = VoiceLanguageDetector.languageLabelFor(targetLang)
        val missingMsg = buildString {
            if (cloudFallbackReason != null) append("$cloudFallbackReason ")
            append("No installed $langLabel voice pack found on this device. Install the $langLabel Android TTS voice pack or configure the Chirp 3 HD proxy to speak $langLabel naturally.")
        }

        return VoiceSelectionDecision(
            selectedVoice = null,
            resolvedProvider = TtsProviderType.ANDROID_SYSTEM_TTS,
            targetLanguageTag = targetLang,
            fallbackNotice = missingMsg,
            isLanguageSupported = false
        )
    }

    private fun pickFromPool(
        pool: List<VoiceProfile>,
        preferredVoiceId: String,
        preferredGender: VoiceGender,
        targetLang: String,
        langPrefix: String
    ): VoiceProfile? {
        if (pool.isEmpty()) return null

        val languageMatches = pool.filter { voice ->
            val vLang = VoiceLanguageDetector.normalizeBcp47(voice.localeTag)
            vLang.equals(targetLang, ignoreCase = true) ||
                vLang.substringBefore('-').equals(langPrefix, ignoreCase = true)
        }
        if (languageMatches.isEmpty()) return null

        // Exact voice ID match within matching language
        if (preferredVoiceId.isNotBlank()) {
            languageMatches.firstOrNull { it.id == preferredVoiceId }?.let { return it }
        }

        // Score candidates: exact locale > gender match > quality tier > offline preference for local
        return languageMatches.sortedWith(
            compareByDescending<VoiceProfile> {
                VoiceLanguageDetector.normalizeBcp47(it.localeTag).equals(targetLang, ignoreCase = true)
            }.thenByDescending {
                it.gender == preferredGender
            }.thenByDescending {
                // Default preference: Female if requested gender wasn't found
                it.gender == VoiceGender.FEMALE
            }.thenByDescending {
                it.qualityTier.rank
            }.thenByDescending {
                it.isInstalledLocally
            }.thenBy {
                it.displayName
            }
        ).firstOrNull()
    }
}

interface SpeechOutputEngine {
    val isSpeaking: StateFlow<Boolean>
    val audioLevel: StateFlow<Float>
    val runtimeStatus: StateFlow<VoiceRuntimeStatus>
    val availableVoices: StateFlow<List<VoiceProfile>>
    val installedEngines: StateFlow<List<InstalledTtsEngineInfo>>

    fun refreshLocalCatalog()
    suspend fun refreshCloudVoices(proxyBaseUrl: String, authToken: String = ""): CloudVoiceFetchResult
    fun speak(
        text: String,
        settings: HumeraSettings,
        explicitLanguageTag: String? = null,
        isOnline: Boolean = true,
        onComplete: (() -> Unit)? = null
    )
    fun previewVoice(
        voice: VoiceProfile?,
        languageTag: String,
        settings: HumeraSettings,
        isOnline: Boolean = true
    )
    fun interruptImmediately()
    fun release()
}

/**
 * Production provider-based speech output controller supporting:
 * - Google Cloud Text-to-Speech Chirp 3 HD via configurable HTTPS backend proxy (streamed via AudioTrack)
 * - Upgraded Local Android System TTS with real Voice enumeration, quality/gender selection,
 *   HI/BN/EN voice availability checks, sentence-level chunked playback, AudioFocus, and instant barge-in.
 */
class HumeraSpeechOutputController(
    private val context: Context,
    private val cloudClient: CloudChirpTtsClient = CloudChirpTtsClient()
) : SpeechOutputEngine {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private var focusRequest: AudioFocusRequest? = null

    private var tts: TextToSpeech? = null
    @Volatile private var ttsReady = false
    @Volatile private var activeAudioTrack: AudioTrack? = null
    private var activeSpeakJob: Job? = null
    private val sessionToken = AtomicInteger(0)

    private var cachedCloudVoices: List<VoiceProfile> = emptyList()
    private var cachedLocalVoices: List<VoiceProfile> = emptyList()
    private var localLanguageSupport: Map<String, Boolean> = emptyMap()
    private var currentCloudProxyState: CloudTtsProxyState = CloudTtsProxyState.NOT_CONFIGURED

    private val _isSpeaking = MutableStateFlow(false)
    override val isSpeaking: StateFlow<Boolean> = _isSpeaking.asStateFlow()

    private val _audioLevel = MutableStateFlow(0f)
    override val audioLevel: StateFlow<Float> = _audioLevel.asStateFlow()

    private val _runtimeStatus = MutableStateFlow(VoiceRuntimeStatus())
    override val runtimeStatus: StateFlow<VoiceRuntimeStatus> = _runtimeStatus.asStateFlow()

    private val _availableVoices = MutableStateFlow<List<VoiceProfile>>(emptyList())
    override val availableVoices: StateFlow<List<VoiceProfile>> = _availableVoices.asStateFlow()

    private val _installedEngines = MutableStateFlow<List<InstalledTtsEngineInfo>>(emptyList())
    override val installedEngines: StateFlow<List<InstalledTtsEngineInfo>> = _installedEngines.asStateFlow()

    @Volatile private var currentUtteranceDeferred: CompletableDeferred<Boolean>? = null

    init {
        initializeLocalTts()
    }

    private fun initializeLocalTts() {
        try {
            tts = TextToSpeech(context.applicationContext) { status ->
                ttsReady = status == TextToSpeech.SUCCESS
                if (ttsReady) {
                    val usageAttr = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        AudioAttributes.USAGE_ASSISTANT
                    } else {
                        AudioAttributes.USAGE_MEDIA
                    }
                    tts?.setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(usageAttr)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build()
                    )
                    tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                        override fun onStart(utteranceId: String?) {
                            _isSpeaking.value = true
                            _audioLevel.value = 0.55f
                        }

                        override fun onDone(utteranceId: String?) {
                            currentUtteranceDeferred?.complete(true)
                        }

                        @Deprecated("Deprecated in Java")
                        override fun onError(utteranceId: String?) {
                            currentUtteranceDeferred?.complete(false)
                        }

                        override fun onError(utteranceId: String?, errorCode: Int) {
                            Log.w(TAG, "Android TTS utterance error code=$errorCode")
                            currentUtteranceDeferred?.complete(false)
                        }
                    })
                    refreshLocalCatalog()
                } else {
                    Log.e(TAG, "Android TextToSpeech initialization failed with status=$status")
                    _runtimeStatus.value = _runtimeStatus.value.copy(
                        isLocalTtsReady = false,
                        activeVoiceName = "Android TTS unavailable",
                        lastError = "Android Text-to-Speech engine failed to initialize on this device."
                    )
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to construct TextToSpeech", e)
            ttsReady = false
            _runtimeStatus.value = _runtimeStatus.value.copy(
                isLocalTtsReady = false,
                lastError = "Android TTS unavailable: ${e.localizedMessage ?: "init failed"}"
            )
        }
    }

    override fun refreshLocalCatalog() {
        val engine = tts
        if (engine == null || !ttsReady) return

        try {
            val defaultPkg = engine.defaultEngine.orEmpty()
            val enginesList = engine.engines.orEmpty().map { info ->
                InstalledTtsEngineInfo(
                    packageName = info.name.orEmpty(),
                    label = info.label.orEmpty().ifBlank { info.name.orEmpty() },
                    isDefault = info.name == defaultPkg
                )
            }
            _installedEngines.value = enginesList

            val supportMap = mutableMapOf<String, Boolean>()
            val missingPacks = mutableSetOf<String>()
            listOf("en-IN", "en-US", "hi-IN", "bn-IN").forEach { tag ->
                val availability = engine.isLanguageAvailable(VoiceLanguageDetector.toLocale(tag))
                val supported = availability == TextToSpeech.LANG_AVAILABLE ||
                    availability == TextToSpeech.LANG_COUNTRY_AVAILABLE ||
                    availability == TextToSpeech.LANG_COUNTRY_VAR_AVAILABLE
                supportMap[tag] = supported
                if (!supported) missingPacks.add(tag)
            }
            localLanguageSupport = supportMap

            val rawVoices: Set<Voice> = try {
                engine.voices.orEmpty()
            } catch (_: Exception) {
                emptySet()
            }

            val parsedLocal = rawVoices
                .filter { v ->
                    val tag = v.locale?.toLanguageTag().orEmpty().lowercase(Locale.ROOT)
                    tag.startsWith("en") || tag.startsWith("hi") || tag.startsWith("bn")
                }
                .map { v -> mapAndroidVoiceToProfile(v, defaultPkg) }
                .sortedWith(
                    compareByDescending<VoiceProfile> { it.qualityTier.rank }
                        .thenByDescending { it.isInstalledLocally }
                        .thenBy { it.localeTag }
                        .thenBy { it.displayName }
                )

            cachedLocalVoices = parsedLocal
            rebuildCombinedVoices()

            val defaultPick = VoiceCatalogSelector.selectBestVoice(
                preferredProvider = TtsProviderType.ANDROID_SYSTEM_TTS,
                preferredVoiceId = "",
                preferredGender = VoiceGender.FEMALE,
                targetLanguageTag = "en-IN",
                cloudVoices = cachedCloudVoices,
                localVoices = cachedLocalVoices,
                isCloudConfigured = currentCloudProxyState == CloudTtsProxyState.READY,
                isOnline = true,
                localLanguageSupportMap = localLanguageSupport
            )

            _runtimeStatus.value = _runtimeStatus.value.copy(
                isLocalTtsReady = true,
                activeVoiceId = defaultPick.selectedVoice?.id.orEmpty(),
                activeVoiceName = defaultPick.selectedVoice?.displayName
                    ?: "Android Default (${defaultPkg.substringAfterLast('.').ifBlank { "System TTS" }})",
                activeVoiceGender = defaultPick.selectedVoice?.gender ?: VoiceGender.FEMALE,
                activeQualityTier = defaultPick.selectedVoice?.qualityTier ?: VoiceQualityTier.SYSTEM_STANDARD,
                activeCapabilities = defaultPick.selectedVoice?.capabilities ?: VoiceCapabilities.ANDROID_LOCAL,
                missingLanguagePacks = missingPacks,
                lastError = null
            )
        } catch (e: Exception) {
            Log.w(TAG, "Error inspecting Android TTS voices", e)
        }
    }

    override suspend fun refreshCloudVoices(proxyBaseUrl: String, authToken: String): CloudVoiceFetchResult {
        val result = cloudClient.fetchAvailableVoices(proxyBaseUrl, authToken)
        cachedCloudVoices = result.voices
        currentCloudProxyState = result.state
        rebuildCombinedVoices()
        _runtimeStatus.value = _runtimeStatus.value.copy(
            cloudProxyState = result.state,
            fallbackNotice = if (result.state != CloudTtsProxyState.READY && proxyBaseUrl.isNotBlank()) result.message else null
        )
        return result
    }

    private fun rebuildCombinedVoices() {
        _availableVoices.value = cachedCloudVoices + cachedLocalVoices
    }

    override fun speak(
        text: String,
        settings: HumeraSettings,
        explicitLanguageTag: String?,
        isOnline: Boolean,
        onComplete: (() -> Unit)?
    ) {
        if (text.isBlank()) {
            onComplete?.invoke()
            return
        }
        val targetLang = resolveTargetLanguage(text, settings, explicitLanguageTag)
        val chunks = NaturalSpeechPreprocessor.splitIntoSpeakableChunks(text, targetLang)
        if (chunks.isEmpty()) {
            onComplete?.invoke()
            return
        }

        val providerPref = TtsProviderType.fromId(settings.ttsProvider)
        val genderPref = VoiceGender.fromId(settings.selectedVoiceGender)
        val isCloudConfigured = settings.cloudTtsProxyUrl.isNotBlank()

        val decision = VoiceCatalogSelector.selectBestVoice(
            preferredProvider = providerPref,
            preferredVoiceId = settings.selectedVoiceId,
            preferredGender = genderPref,
            targetLanguageTag = targetLang,
            cloudVoices = cachedCloudVoices,
            localVoices = cachedLocalVoices,
            isCloudConfigured = isCloudConfigured,
            isOnline = isOnline,
            localLanguageSupportMap = localLanguageSupport
        )

        startPlaybackJob(
            chunks = chunks,
            decision = decision,
            settings = settings,
            isPreview = false,
            onComplete = onComplete
        )
    }

    override fun previewVoice(
        voice: VoiceProfile?,
        languageTag: String,
        settings: HumeraSettings,
        isOnline: Boolean
    ) {
        val normalizedLang = VoiceLanguageDetector.normalizeBcp47(voice?.localeTag ?: languageTag)
        val sample = VoiceSampleTexts.sampleFor(normalizedLang)
        val chunks = NaturalSpeechPreprocessor.splitIntoSpeakableChunks(sample, normalizedLang)

        val decision = if (voice != null) {
            VoiceSelectionDecision(
                selectedVoice = voice,
                resolvedProvider = voice.provider,
                targetLanguageTag = normalizedLang,
                fallbackNotice = null,
                isLanguageSupported = true
            )
        } else {
            VoiceCatalogSelector.selectBestVoice(
                preferredProvider = TtsProviderType.fromId(settings.ttsProvider),
                preferredVoiceId = settings.selectedVoiceId,
                preferredGender = VoiceGender.fromId(settings.selectedVoiceGender),
                targetLanguageTag = normalizedLang,
                cloudVoices = cachedCloudVoices,
                localVoices = cachedLocalVoices,
                isCloudConfigured = settings.cloudTtsProxyUrl.isNotBlank(),
                isOnline = isOnline,
                localLanguageSupportMap = localLanguageSupport
            )
        }

        startPlaybackJob(
            chunks = chunks,
            decision = decision,
            settings = settings,
            isPreview = true,
            onComplete = null
        )
    }

    private fun startPlaybackJob(
        chunks: List<String>,
        decision: VoiceSelectionDecision,
        settings: HumeraSettings,
        isPreview: Boolean,
        onComplete: (() -> Unit)?
    ) {
        interruptImmediately()
        val myToken = sessionToken.incrementAndGet()

        val selectedVoice = decision.selectedVoice
        _runtimeStatus.value = _runtimeStatus.value.copy(
            activeProvider = decision.resolvedProvider,
            activeVoiceId = selectedVoice?.id.orEmpty(),
            activeVoiceName = selectedVoice?.displayName
                ?: "Local Android TTS (${VoiceLanguageDetector.languageLabelFor(decision.targetLanguageTag)})",
            activeVoiceGender = selectedVoice?.gender ?: VoiceGender.fromId(settings.selectedVoiceGender),
            activeLanguageTag = decision.targetLanguageTag,
            activeQualityTier = selectedVoice?.qualityTier ?: VoiceQualityTier.SYSTEM_STANDARD,
            activeCapabilities = selectedVoice?.capabilities ?: VoiceCapabilities.ANDROID_LOCAL,
            fallbackNotice = decision.fallbackNotice,
            isPreviewing = isPreview,
            lastError = null
        )

        // Never silently read Hindi/Bengali with an English voice when unsupported!
        if (!decision.isLanguageSupported && decision.resolvedProvider == TtsProviderType.ANDROID_SYSTEM_TTS) {
            _isSpeaking.value = false
            _audioLevel.value = 0f
            _runtimeStatus.value = _runtimeStatus.value.copy(
                isSpeaking = false,
                isPreviewing = false,
                fallbackNotice = decision.fallbackNotice
            )
            onComplete?.invoke()
            return
        }

        activeSpeakJob = scope.launch {
            requestAudioFocus()
            _isSpeaking.value = true
            _runtimeStatus.value = _runtimeStatus.value.copy(isSpeaking = true, isPreviewing = isPreview)
            try {
                for (chunk in chunks) {
                    if (!isActive || sessionToken.get() != myToken) break

                    val cloudSucceeded = if (decision.resolvedProvider == TtsProviderType.CLOUD_CHIRP3_HD &&
                        selectedVoice != null &&
                        settings.cloudTtsProxyUrl.isNotBlank()
                    ) {
                        val synthRes = cloudClient.synthesize(
                            proxyBaseUrl = settings.cloudTtsProxyUrl,
                            authToken = settings.cloudTtsAuthToken,
                            text = chunk,
                            voiceName = selectedVoice.id,
                            languageCode = decision.targetLanguageTag,
                            capabilities = selectedVoice.capabilities,
                            speakingRate = settings.speakingSpeed
                        )
                        val audio = synthRes.getOrNull()
                        if (audio != null && sessionToken.get() == myToken) {
                            playPcm16Audio(audio.pcm16Bytes, audio.sampleRateHertz, settings.speakingVolume, myToken)
                            true
                        } else {
                            val err = synthRes.exceptionOrNull()?.localizedMessage ?: "Cloud synthesis failed"
                            Log.w(TAG, "Cloud Chirp 3 HD failed, falling back to local Android TTS: $err")
                            _runtimeStatus.value = _runtimeStatus.value.copy(
                                activeProvider = TtsProviderType.ANDROID_SYSTEM_TTS,
                                cloudProxyState = CloudTtsProxyState.ERROR,
                                fallbackNotice = "Cloud neural voice failed ($err). Switched cleanly to local Android TTS."
                            )
                            false
                        }
                    } else {
                        false
                    }

                    if (!cloudSucceeded && isActive && sessionToken.get() == myToken) {
                        speakChunkWithAndroidTts(
                            chunk = chunk,
                            preferredVoice = if (selectedVoice?.provider == TtsProviderType.ANDROID_SYSTEM_TTS) selectedVoice else null,
                            languageTag = decision.targetLanguageTag,
                            settings = settings,
                            token = myToken
                        )
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Speech playback failed", e)
                _runtimeStatus.value = _runtimeStatus.value.copy(
                    lastError = "Speech error: ${e.localizedMessage ?: "playback failed"}"
                )
            } finally {
                if (sessionToken.get() == myToken) {
                    _isSpeaking.value = false
                    _audioLevel.value = 0f
                    _runtimeStatus.value = _runtimeStatus.value.copy(isSpeaking = false, isPreviewing = false)
                    abandonAudioFocus()
                    onComplete?.invoke()
                }
            }
        }
    }

    private suspend fun playPcm16Audio(
        pcmBytes: ByteArray,
        sampleRateHertz: Int,
        volume: Float,
        token: Int
    ) = withContext(Dispatchers.IO) {
        val minBuf = AudioTrack.getMinBufferSize(
            sampleRateHertz,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(4096)

        val usageAttr = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            AudioAttributes.USAGE_ASSISTANT
        } else {
            AudioAttributes.USAGE_MEDIA
        }
        val track = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(usageAttr)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(sampleRateHertz)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build()
            )
            .setBufferSizeInBytes(minBuf)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()

        activeAudioTrack = track
        try {
            track.setVolume(volume.coerceIn(0.1f, 1.0f))
            track.play()
            var offset = 0
            val step = minBuf
            while (offset < pcmBytes.size && sessionToken.get() == token) {
                val count = (pcmBytes.size - offset).coerceAtMost(step)
                val written = track.write(pcmBytes, offset, count)
                if (written <= 0) break
                _audioLevel.value = estimatePcmAmplitude(pcmBytes, offset, written)
                offset += written
            }
            if (sessionToken.get() == token) {
                try {
                    track.stop()
                } catch (_: Exception) {
                }
            }
        } finally {
            try {
                track.release()
            } catch (_: Exception) {
            }
            if (activeAudioTrack === track) {
                activeAudioTrack = null
            }
            _audioLevel.value = 0f
        }
    }

    private fun estimatePcmAmplitude(bytes: ByteArray, offset: Int, length: Int): Float {
        if (length < 2) return 0.25f
        var sumSq = 0.0
        var count = 0
        var i = offset
        while (i + 1 < offset + length) {
            val lo = bytes[i].toInt() and 0xFF
            val hi = bytes[i + 1].toInt()
            val sample = ((hi shl 8) or lo).toDouble() / 32768.0
            sumSq += sample * sample
            count++
            i += 4
        }
        val rms = if (count > 0) kotlin.math.sqrt(sumSq / count) else 0.0
        return (rms * 3.8).toFloat().coerceIn(0.15f, 1f)
    }

    private suspend fun speakChunkWithAndroidTts(
        chunk: String,
        preferredVoice: VoiceProfile?,
        languageTag: String,
        settings: HumeraSettings,
        token: Int
    ) {
        val engine = tts
        if (engine == null || !ttsReady) {
            _runtimeStatus.value = _runtimeStatus.value.copy(
                lastError = "Android Text-to-Speech is not ready on this device."
            )
            return
        }

        // Check language availability before speaking (never silently read HI/BN with EN voice)
        val locale = VoiceLanguageDetector.toLocale(languageTag)
        val avail = engine.isLanguageAvailable(locale)
        val langSupported = avail == TextToSpeech.LANG_AVAILABLE ||
            avail == TextToSpeech.LANG_COUNTRY_AVAILABLE ||
            avail == TextToSpeech.LANG_COUNTRY_VAR_AVAILABLE

        if (!langSupported && !languageTag.startsWith("en", ignoreCase = true)) {
            _runtimeStatus.value = _runtimeStatus.value.copy(
                fallbackNotice = "Install the ${VoiceLanguageDetector.languageLabelFor(languageTag)} voice pack in Android TTS settings to hear natural pronunciation."
            )
            return
        }

        // Apply selected Android Voice object if present
        val matchedAndroidVoice = try {
            val allVoices = engine.voices.orEmpty()
            if (preferredVoice != null) {
                allVoices.firstOrNull { it.name == preferredVoice.id }
            } else {
                // Pick best matching local female/male voice for this locale
                val gender = VoiceGender.fromId(settings.selectedVoiceGender)
                val bestProfile = VoiceCatalogSelector.selectBestVoice(
                    preferredProvider = TtsProviderType.ANDROID_SYSTEM_TTS,
                    preferredVoiceId = settings.selectedVoiceId,
                    preferredGender = gender,
                    targetLanguageTag = languageTag,
                    cloudVoices = emptyList(),
                    localVoices = cachedLocalVoices,
                    isCloudConfigured = false,
                    isOnline = false,
                    localLanguageSupportMap = localLanguageSupport
                ).selectedVoice
                bestProfile?.let { bp -> allVoices.firstOrNull { it.name == bp.id } }
            }
        } catch (_: Exception) {
            null
        }

        if (matchedAndroidVoice != null) {
            engine.voice = matchedAndroidVoice
        } else {
            engine.language = locale
        }

        val stylePitch = when (settings.voiceStyle) {
            "Warm & Calm" -> 0.98f
            "Crisp Jarvis" -> 0.95f
            else -> 1.02f
        }
        engine.setPitch(stylePitch)
        engine.setSpeechRate(settings.speakingSpeed.coerceIn(0.65f, 1.55f))

        val deferred = CompletableDeferred<Boolean>()
        currentUtteranceDeferred = deferred
        val utteranceId = "humera_${UUID.randomUUID()}"
        val params = Bundle().apply {
            putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, settings.speakingVolume.coerceIn(0.15f, 1.0f))
        }
        val queued = engine.speak(chunk, TextToSpeech.QUEUE_FLUSH, params, utteranceId)
        if (queued == TextToSpeech.ERROR) {
            deferred.complete(false)
            return
        }

        try {
            deferred.await()
        } finally {
            if (currentUtteranceDeferred === deferred) {
                currentUtteranceDeferred = null
            }
            if (sessionToken.get() != token) {
                engine.stop()
            }
        }
    }

    override fun interruptImmediately() {
        sessionToken.incrementAndGet()
        activeSpeakJob?.cancel()
        activeSpeakJob = null
        currentUtteranceDeferred?.cancel()
        currentUtteranceDeferred = null

        try {
            activeAudioTrack?.let { track ->
                track.pause()
                track.flush()
                track.stop()
            }
        } catch (_: Exception) {
        }

        try {
            tts?.stop()
        } catch (_: Exception) {
        }

        _isSpeaking.value = false
        _audioLevel.value = 0f
        _runtimeStatus.value = _runtimeStatus.value.copy(isSpeaking = false, isPreviewing = false)
        abandonAudioFocus()
    }

    private fun resolveTargetLanguage(
        text: String,
        settings: HumeraSettings,
        explicitLanguageTag: String?
    ): String {
        if (!explicitLanguageTag.isNullOrBlank()) {
            return VoiceLanguageDetector.normalizeBcp47(explicitLanguageTag)
        }
        val manualFromAssistantLang = when (settings.assistantLanguage) {
            "Hindi" -> "hi-IN"
            "Bengali" -> "bn-IN"
            "English" -> VoiceLanguageDetector.normalizeBcp47(settings.selectedVoiceLanguage).takeIf {
                it.startsWith("en", true)
            } ?: "en-IN"
            else -> null
        }
        if (manualFromAssistantLang != null && !settings.voiceAutoLanguageDetect) {
            return manualFromAssistantLang
        }
        val preferred = manualFromAssistantLang ?: settings.selectedVoiceLanguage
        return VoiceLanguageDetector.detectBcp47Language(
            text = text,
            preferredLanguageTag = preferred,
            autoDetectEnabled = settings.voiceAutoLanguageDetect
        )
    }

    private fun mapAndroidVoiceToProfile(voice: Voice, enginePkg: String): VoiceProfile {
        val rawName = voice.name.orEmpty()
        val lower = rawName.lowercase(Locale.ROOT)
        val localeTag = VoiceLanguageDetector.normalizeBcp47(voice.locale?.toLanguageTag())
        val gender = inferGenderFromAndroidVoice(rawName, voice.features.orEmpty())
        val isHighQuality = voice.quality >= Voice.QUALITY_HIGH
        val tier = if (isHighQuality) VoiceQualityTier.SYSTEM_HIGH_QUALITY else VoiceQualityTier.SYSTEM_STANDARD

        val readableVariant = rawName
            .substringAfterLast('#')
            .substringAfterLast('-')
            .replace("_", " ")
            .replaceFirstChar { it.uppercase() }
            .ifBlank { "Voice" }
        val displayName = "${VoiceLanguageDetector.languageLabelFor(localeTag)} • ${gender.displayName} ($readableVariant)"

        return VoiceProfile(
            id = rawName,
            displayName = displayName,
            provider = TtsProviderType.ANDROID_SYSTEM_TTS,
            gender = gender,
            localeTag = localeTag,
            languageLabel = VoiceLanguageDetector.languageLabelFor(localeTag),
            qualityTier = tier,
            capabilities = VoiceCapabilities.ANDROID_LOCAL,
            isInstalledLocally = !voice.isNetworkConnectionRequired,
            isNetworkRequired = voice.isNetworkConnectionRequired,
            enginePackage = enginePkg,
            description = buildString {
                append(if (isHighQuality) "High-quality local Android voice" else "Standard local Android voice")
                if (voice.isNetworkConnectionRequired) append(" (requires network)")
                if (lower.contains("local")) append(" • on-device")
            }
        )
    }

    private fun inferGenderFromAndroidVoice(name: String, features: Set<String>): VoiceGender {
        val lower = name.lowercase(Locale.ROOT)
        val joinedFeatures = features.joinToString(" ").lowercase(Locale.ROOT)
        val femaleHints = listOf(
            "female", "-f-", "_f_", "sfg", "hia", "hic", "hie", "bna", "bnb", "end", "ene", "iob", "iog", "tpf", "sfb"
        )
        val maleHints = listOf(
            "male", "-m-", "_m_", "hib", "hid", "bnc", "bnd", "iom", "iod", "tpm", "sfm"
        )
        return when {
            joinedFeatures.contains("female") || femaleHints.any { lower.contains(it) } -> VoiceGender.FEMALE
            joinedFeatures.contains("male") || maleHints.any { lower.contains(it) } -> VoiceGender.MALE
            else -> VoiceGender.FEMALE
        }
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
        } else {
            @Suppress("DEPRECATION")
            audioManager.requestAudioFocus(
                null,
                AudioManager.STREAM_MUSIC,
                AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK
            )
        }
    }

    private fun abandonAudioFocus() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            focusRequest?.let { audioManager.abandonAudioFocusRequest(it) }
            focusRequest = null
        } else {
            @Suppress("DEPRECATION")
            audioManager.abandonAudioFocus(null)
        }
    }

    override fun release() {
        interruptImmediately()
        try {
            tts?.shutdown()
        } catch (_: Exception) {
        }
        tts = null
        ttsReady = false
        scope.cancel()
    }

    companion object {
        fun createInstallTtsVoiceDataIntent(): Intent {
            return Intent(TextToSpeech.Engine.ACTION_INSTALL_TTS_DATA).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        }
    }
}

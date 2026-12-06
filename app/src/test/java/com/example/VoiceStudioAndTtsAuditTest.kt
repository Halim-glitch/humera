package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.data.local.HumeraPreferencesRepository
import com.example.voice.tts.CloudChirpTtsClient
import com.example.voice.tts.CloudTtsProxyState
import com.example.voice.tts.NaturalSpeechPreprocessor
import com.example.voice.tts.TtsProviderType
import com.example.voice.tts.VoiceCapabilities
import com.example.voice.tts.VoiceCatalogSelector
import com.example.voice.tts.VoiceGender
import com.example.voice.tts.VoiceLanguageDetector
import com.example.voice.tts.VoiceProfile
import com.example.voice.tts.VoiceQualityTier
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.Base64

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class VoiceStudioAndTtsAuditTest {

    private fun sampleCloudVoices(): List<VoiceProfile> = listOf(
        VoiceProfile(
            id = "hi-IN-Chirp3-HD-Kore",
            displayName = "Kore (Hindi)",
            provider = TtsProviderType.PREMIUM_NEURAL_VOICE,
            gender = VoiceGender.FEMALE,
            localeTag = "hi-IN",
            languageLabel = "Hindi (India)",
            qualityTier = VoiceQualityTier.CHIRP3_HD_NEURAL,
            capabilities = VoiceCapabilities.CHIRP3_HD,
            isInstalledLocally = false,
            isNetworkRequired = true
        ),
        VoiceProfile(
            id = "hi-IN-Chirp3-HD-Charon",
            displayName = "Charon (Hindi)",
            provider = TtsProviderType.PREMIUM_NEURAL_VOICE,
            gender = VoiceGender.MALE,
            localeTag = "hi-IN",
            languageLabel = "Hindi (India)",
            qualityTier = VoiceQualityTier.CHIRP3_HD_NEURAL,
            capabilities = VoiceCapabilities.CHIRP3_HD,
            isInstalledLocally = false,
            isNetworkRequired = true
        ),
        VoiceProfile(
            id = "en-IN-Chirp3-HD-Aoede",
            displayName = "Aoede (English India)",
            provider = TtsProviderType.PREMIUM_NEURAL_VOICE,
            gender = VoiceGender.FEMALE,
            localeTag = "en-IN",
            languageLabel = "English (India)",
            qualityTier = VoiceQualityTier.CHIRP3_HD_NEURAL,
            capabilities = VoiceCapabilities.CHIRP3_HD,
            isInstalledLocally = false,
            isNetworkRequired = true
        )
    )

    private fun sampleLocalVoices(): List<VoiceProfile> = listOf(
        VoiceProfile(
            id = "en-in-x-ene-local",
            displayName = "English (India) • Female",
            provider = TtsProviderType.LOCAL_DEVICE_VOICE,
            gender = VoiceGender.FEMALE,
            localeTag = "en-IN",
            languageLabel = "English (India)",
            qualityTier = VoiceQualityTier.SYSTEM_HIGH_QUALITY,
            capabilities = VoiceCapabilities.ANDROID_LOCAL,
            isInstalledLocally = true,
            isNetworkRequired = false
        ),
        VoiceProfile(
            id = "en-in-x-end-male-local",
            displayName = "English (India) • Male",
            provider = TtsProviderType.LOCAL_DEVICE_VOICE,
            gender = VoiceGender.MALE,
            localeTag = "en-IN",
            languageLabel = "English (India)",
            qualityTier = VoiceQualityTier.SYSTEM_HIGH_QUALITY,
            capabilities = VoiceCapabilities.ANDROID_LOCAL,
            isInstalledLocally = true,
            isNetworkRequired = false
        ),
        VoiceProfile(
            id = "hi-in-x-hia-local",
            displayName = "Hindi (India) • Female",
            provider = TtsProviderType.LOCAL_DEVICE_VOICE,
            gender = VoiceGender.FEMALE,
            localeTag = "hi-IN",
            languageLabel = "Hindi (India)",
            qualityTier = VoiceQualityTier.SYSTEM_HIGH_QUALITY,
            capabilities = VoiceCapabilities.ANDROID_LOCAL,
            isInstalledLocally = true,
            isNetworkRequired = false
        )
    )

    @Test
    fun languageDetector_handlesHindiBengaliEnglishHinglishAndBanglish() {
        assertEquals("hi-IN", VoiceLanguageDetector.detectBcp47Language("नमस्ते, आज मौसम कैसा है?"))
        assertEquals("bn-IN", VoiceLanguageDetector.detectBcp47Language("নমস্কার, আপনি কেমন আছেন?"))
        assertEquals("hi-IN", VoiceLanguageDetector.detectBcp47Language("namaste aap kaise hain aaj kya samay hai"))
        assertEquals("bn-IN", VoiceLanguageDetector.detectBcp47Language("nomoshkar apni kemon achen ajke ki hobe"))
        assertEquals("en-IN", VoiceLanguageDetector.detectBcp47Language("Good morning, what is on my schedule today?", "en-IN"))
        assertEquals("en-US", VoiceLanguageDetector.detectBcp47Language("Set a reminder for tomorrow.", "en-US"))
        // Manual override when auto-detect disabled
        assertEquals("bn-IN", VoiceLanguageDetector.detectBcp47Language("Hello world", "bn-IN", autoDetectEnabled = false))
    }

    @Test
    fun voiceSelector_defaultsToFemaleRespectsMaleAndNeverSilentlyUsesEnglishForBengali() {
        // Default female selection on local Android TTS
        val defaultPick = VoiceCatalogSelector.selectBestVoice(
            preferredProvider = TtsProviderType.LOCAL_DEVICE_VOICE,
            preferredVoiceId = "",
            preferredGender = VoiceGender.FEMALE,
            targetLanguageTag = "en-IN",
            cloudVoices = sampleCloudVoices(),
            localVoices = sampleLocalVoices(),
            isCloudConfigured = false,
            isOnline = true
        )
        assertEquals("en-in-x-ene-local", defaultPick.selectedVoice?.id)
        assertEquals(VoiceGender.FEMALE, defaultPick.selectedVoice?.gender)
        assertTrue(defaultPick.isLanguageSupported)

        // Switching to Male selects male voice
        val malePick = VoiceCatalogSelector.selectBestVoice(
            preferredProvider = TtsProviderType.LOCAL_DEVICE_VOICE,
            preferredVoiceId = "",
            preferredGender = VoiceGender.MALE,
            targetLanguageTag = "en-IN",
            cloudVoices = emptyList(),
            localVoices = sampleLocalVoices(),
            isCloudConfigured = false,
            isOnline = true
        )
        assertEquals("en-in-x-end-male-local", malePick.selectedVoice?.id)
        assertEquals(VoiceGender.MALE, malePick.selectedVoice?.gender)

        // Missing Bengali voice pack MUST NOT silently read Bengali with an English voice!
        val missingBengali = VoiceCatalogSelector.selectBestVoice(
            preferredProvider = TtsProviderType.LOCAL_DEVICE_VOICE,
            preferredVoiceId = "",
            preferredGender = VoiceGender.FEMALE,
            targetLanguageTag = "bn-IN",
            cloudVoices = emptyList(),
            localVoices = sampleLocalVoices(), // only en-IN and hi-IN present
            isCloudConfigured = false,
            isOnline = true,
            localLanguageSupportMap = mapOf("en-IN" to true, "hi-IN" to true, "bn-IN" to false)
        )
        assertFalse(missingBengali.isLanguageSupported)
        assertNull(missingBengali.selectedVoice)
        assertNotNull(missingBengali.fallbackNotice)
        assertTrue(missingBengali.fallbackNotice!!.contains("Bengali", ignoreCase = true))
    }

    @Test
    fun voiceSelector_enforcesStrictPremiumNonFallbackAndMigratesLegacyProviderIds() {
        // Strict rule: PREMIUM_NEURAL_VOICE NEVER silently downgrades to LOCAL_DEVICE_VOICE
        val unconfiguredPremium = VoiceCatalogSelector.selectBestVoice(
            preferredProvider = TtsProviderType.PREMIUM_NEURAL_VOICE,
            preferredVoiceId = "non-existent-voice-999",
            preferredGender = VoiceGender.FEMALE,
            targetLanguageTag = "hi-IN",
            cloudVoices = emptyList(),
            localVoices = sampleLocalVoices(),
            isCloudConfigured = false,
            isOnline = true
        )
        assertEquals(TtsProviderType.PREMIUM_NEURAL_VOICE, unconfiguredPremium.resolvedProvider)
        assertNull(unconfiguredPremium.selectedVoice)
        assertFalse(unconfiguredPremium.isLanguageSupported)
        assertTrue(unconfiguredPremium.offerLocalFallbackSwitch)
        assertNotNull(unconfiguredPremium.fallbackNotice)
        assertTrue(unconfiguredPremium.fallbackNotice!!.contains("proxy", ignoreCase = true))

        // When Premium Neural Voice proxy IS configured and online, selects Chirp 3 HD female Hindi voice
        val cloudPick = VoiceCatalogSelector.selectBestVoice(
            preferredProvider = TtsProviderType.PREMIUM_NEURAL_VOICE,
            preferredVoiceId = "",
            preferredGender = VoiceGender.FEMALE,
            targetLanguageTag = "hi-IN",
            cloudVoices = sampleCloudVoices(),
            localVoices = sampleLocalVoices(),
            isCloudConfigured = true,
            isOnline = true
        )
        assertEquals(TtsProviderType.PREMIUM_NEURAL_VOICE, cloudPick.resolvedProvider)
        assertEquals("hi-IN-Chirp3-HD-Kore", cloudPick.selectedVoice?.id)
        assertTrue(cloudPick.isLanguageSupported)
        assertFalse(cloudPick.offerLocalFallbackSwitch)
        assertNull(cloudPick.fallbackNotice)

        // Legacy persisted provider IDs migrate cleanly without breaking existing users
        assertEquals(TtsProviderType.PREMIUM_NEURAL_VOICE, TtsProviderType.fromId("CLOUD_CHIRP3_HD"))
        assertEquals(TtsProviderType.LOCAL_DEVICE_VOICE, TtsProviderType.fromId("ANDROID_SYSTEM_TTS"))
        assertEquals(TtsProviderType.LOCAL_DEVICE_VOICE, TtsProviderType.fromId("AUTO_NEURAL_WITH_FALLBACK"))
    }

    @Test
    fun cloudChirp3Client_enforcesHttpsCapabilityGuardsAndMockProxySynthesis() = runTest {
        val strictClient = CloudChirpTtsClient()
        // Rejects non-HTTPS external URLs
        assertFalse(strictClient.validateProxyBaseUrl("http://example.com/tts").first)
        assertFalse(strictClient.validateProxyBaseUrl("").first)
        assertTrue(strictClient.validateProxyBaseUrl("https://tts.example.com").first)

        // Capability guard: NEVER sends speakingRate, pitch, or ssml to Chirp 3 HD!
        val chirpPayload = strictClient.buildSynthesizePayload(
            text = "Hello Humera",
            voiceName = "en-IN-Chirp3-HD-Aoede",
            languageCode = "en-IN",
            capabilities = VoiceCapabilities.CHIRP3_HD,
            speakingRate = 1.35f
        )
        assertFalse(chirpPayload.has("speakingRate"))
        assertFalse(chirpPayload.has("pitch"))
        assertFalse(chirpPayload.has("ssml"))
        assertEquals("LINEAR16", chirpPayload.getString("audioEncoding"))

        // Deterministic OkHttp Interceptor test for live voice discovery, synthesis, and HTTP 503 fallback
        val fakePcm = ByteArray(128) { (it % 64).toByte() }
        val b64 = Base64.getEncoder().encodeToString(fakePcm)
        var synthAttempt = 0
        val mockHttpClient = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val req = chain.request()
                val path = req.url.encodedPath
                when {
                    path.endsWith("/v1/tts/voices") -> Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .header("Content-Type", "application/json")
                        .body(
                            """
                            {
                              "voices": [
                                {
                                  "name": "hi-IN-Chirp3-HD-Kore",
                                  "languageCodes": ["hi-IN"],
                                  "ssmlGender": "FEMALE"
                                },
                                {
                                  "name": "bn-IN-Chirp3-HD-Leda",
                                  "languageCodes": ["bn-IN"],
                                  "ssmlGender": "FEMALE"
                                }
                              ]
                            }
                            """.trimIndent().toResponseBody("application/json".toMediaType())
                        )
                        .build()

                    path.endsWith("/v1/tts/synthesize") && synthAttempt++ == 0 -> Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .header("Content-Type", "application/json")
                        .body("""{"audioContent":"$b64","sampleRateHertz":24000}""".toResponseBody("application/json".toMediaType()))
                        .build()

                    else -> Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(503)
                        .message("Service Unavailable")
                        .body("{}".toResponseBody("application/json".toMediaType()))
                        .build()
                }
            }
            .build()

        val testClient = CloudChirpTtsClient(httpClient = mockHttpClient)
        val baseUrl = "https://tts.humera.example.com"

        val discovery = testClient.fetchAvailableVoices(baseUrl, authToken = "test-tok")
        assertEquals(CloudTtsProxyState.READY, discovery.state)
        assertEquals(2, discovery.voices.size)
        assertFalse(discovery.voices[0].capabilities.supportsSpeakingRate)
        assertFalse(discovery.voices[0].capabilities.supportsPitch)
        assertFalse(discovery.voices[0].capabilities.supportsSsml)

        val synth = testClient.synthesize(
            proxyBaseUrl = baseUrl,
            authToken = "test-tok",
            text = "नमस्ते हुमेरा",
            voiceName = "hi-IN-Chirp3-HD-Kore",
            languageCode = "hi-IN",
            capabilities = VoiceCapabilities.CHIRP3_HD
        )
        assertTrue(synth.isSuccess)
        assertEquals(128, synth.getOrThrow().pcm16Bytes.size)
        assertEquals(24000, synth.getOrThrow().sampleRateHertz)

        // Verify server 503 failure returns clean failure for automatic local fallback
        val failed = testClient.synthesize(
            proxyBaseUrl = baseUrl,
            text = "Test fallback",
            voiceName = "hi-IN-Chirp3-HD-Kore",
            languageCode = "hi-IN"
        )
        assertTrue(failed.isFailure)
    }

    @Test
    fun speechPreprocessor_cleansMarkdownExpandsCurrencyAndChunksLongRepliesCleanly() {
        val raw = "**Summary:** Total cost is ₹500 (15% off) via Wi-Fi API. Visit https://example.com for details."
        val cleaned = NaturalSpeechPreprocessor.cleanForNaturalSpeech(raw, "en-IN")
        assertFalse(cleaned.contains("**"))
        assertFalse(cleaned.contains("https://"))
        assertTrue(cleaned.contains("500 rupees"))
        assertTrue(cleaned.contains("15 percent"))
        assertTrue(cleaned.contains("Wi Fi"))

        val longHindi = "नमस्ते, मैं हुमेरा हूँ। आज मौसम बहुत सुहावना है। " +
            "आपकी सभी मीटिंग समय पर निर्धारित हैं। क्या आप चाहते हैं कि मैं आज के समाचार पढ़ दूँ? " +
            "अंतिम वाक्य भी पूरी तरह सुरक्षित रहना चाहिए।"
        val chunks = NaturalSpeechPreprocessor.splitIntoSpeakableChunks(longHindi, "hi-IN", maxChunkChars = 90)
        assertTrue(chunks.size >= 2)
        // Final sentence must never be clipped or dropped!
        assertTrue(chunks.last().contains("अंतिम वाक्य"))
        // No duplicated chunks
        assertEquals(chunks.size, chunks.distinct().size)
    }

    @Test
    fun voicePreferences_persistAndReloadFromDataStore() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val repo = HumeraPreferencesRepository(context)
        repo.clearAllPreferences()

        repo.updateSettings {
            it.copy(
                ttsProvider = TtsProviderType.PREMIUM_NEURAL_VOICE.id,
                selectedVoiceId = "hi-IN-Chirp3-HD-Kore",
                selectedVoiceGender = VoiceGender.FEMALE.id,
                selectedVoiceLanguage = "hi-IN",
                voiceAutoLanguageDetect = false,
                voiceStyle = "Warm & Calm",
                cloudTtsProxyUrl = "https://tts.humera.example.com",
                onboardingCompleted = true
            )
        }

        val reloaded = repo.settingsFlow.first()
        assertEquals(TtsProviderType.PREMIUM_NEURAL_VOICE.id, reloaded.ttsProvider)
        assertEquals("hi-IN-Chirp3-HD-Kore", reloaded.selectedVoiceId)
        assertEquals(VoiceGender.FEMALE.id, reloaded.selectedVoiceGender)
        assertEquals("hi-IN", reloaded.selectedVoiceLanguage)
        assertFalse(reloaded.voiceAutoLanguageDetect)
        assertEquals("Warm & Calm", reloaded.voiceStyle)
        assertEquals("https://tts.humera.example.com", reloaded.cloudTtsProxyUrl)
        assertTrue(reloaded.onboardingCompleted)

        repo.clearAllPreferences()
    }
}

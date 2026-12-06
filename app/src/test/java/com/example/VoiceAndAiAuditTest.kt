package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.ai.gemini.AiFailoverRunner
import com.example.ai.gemini.GeminiRestClient
import com.example.ai.gemini.HumeraModelConfig
import com.example.ai.gemini.MalformedAiPlanException
import com.example.ai.gemini.TaskPlanValidator
import com.example.ai.provider.AiChatRequest
import com.example.ai.provider.AiErrorKind
import com.example.ai.provider.AiProviderException
import com.example.ai.provider.AiProviderType
import com.example.ai.provider.AiTurn
import com.example.ai.provider.OpenAiCompatibleRestClient
import com.example.ai.provider.UrlSecurityValidator
import com.example.core.database.SensitiveDataGuard
import com.example.domain.models.ActionRisk
import com.example.voice.audio.HumeraTtsEngine
import com.example.voice.audio.VoiceControlCommand
import com.example.voice.audio.WakeWordEngine
import com.example.voice.wakeword.AcousticWakeDsp
import com.example.voice.wakeword.AcousticWakeTemplate
import com.example.voice.wakeword.LocalWakeTemplateStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import kotlin.math.PI
import kotlin.math.sin

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class VoiceAndAiAuditTest {

    @Test
    fun wakeWordEngine_supportsHeyHumeraHeyJarvisAndOkayJarvisWithTrailingCommand() {
        val engine = WakeWordEngine()

        val humera = engine.evaluateWakePhrase(
            transcript = "Hey Humera, check my battery",
            configuredPhrase = "Hey Humera",
            sensitivity = 0.7f,
            nowMs = 1_000L
        )
        assertTrue(humera.detected)
        assertEquals("check my battery", humera.trailingCommand)

        engine.resetDebounce()
        val heyJarvis = engine.evaluateWakePhrase(
            transcript = "Hey Jarvis open YouTube",
            configuredPhrase = "Hey Jarvis",
            sensitivity = 0.7f,
            nowMs = 3_000L
        )
        assertTrue(heyJarvis.detected)
        assertEquals("open YouTube", heyJarvis.trailingCommand)

        engine.resetDebounce()
        val okayJarvis = engine.evaluateWakePhrase(
            transcript = "Ok Jarvis set volume to 50 percent",
            configuredPhrase = "Okay Jarvis",
            sensitivity = 0.7f,
            nowMs = 5_000L
        )
        assertTrue(okayJarvis.detected)
        assertEquals("set volume to 50 percent", okayJarvis.trailingCommand)
    }

    @Test
    fun wakeWordEngine_enforcesDebounceAndDetectsControlCommands() {
        val engine = WakeWordEngine()

        val first = engine.evaluateWakePhrase("Hey Humera", "Hey Humera", 0.7f, nowMs = 10_000L)
        val duplicateWithinWindow = engine.evaluateWakePhrase("Hey Humera", "Hey Humera", 0.7f, nowMs = 10_500L)
        val afterWindow = engine.evaluateWakePhrase("Hey Humera", "Hey Humera", 0.7f, nowMs = 12_000L)

        assertTrue(first.detected)
        assertFalse(duplicateWithinWindow.detected)
        assertTrue(afterWindow.detected)

        assertEquals(VoiceControlCommand.STOP_LISTENING, engine.detectControlCommand("Please stop listening now"))
        assertEquals(VoiceControlCommand.BE_QUIET, engine.detectControlCommand("Humera be quiet"))
        assertEquals(VoiceControlCommand.CANCEL_EVERYTHING, engine.detectControlCommand("Cancel everything immediately"))
    }

    @Test
    fun offlineAcousticWakeDsp_matchesEnrolledToneAndRejectsMismatchedAudio() {
        val phraseA = synthesizeMultiTone(listOf(450.0, 1050.0), durationMs = 500)
        val phraseASimilar = synthesizeMultiTone(listOf(455.0, 1045.0), durationMs = 520)
        val phraseDifferent = synthesizeMultiTone(listOf(3000.0, 4200.0), durationMs = 500)

        assertTrue(AcousticWakeDsp.computeRms(phraseA) > 0.2f)
        val seqA = AcousticWakeDsp.extractFeatureSequence(phraseA)
        val seqSimilar = AcousticWakeDsp.extractFeatureSequence(phraseASimilar)
        val seqDiff = AcousticWakeDsp.extractFeatureSequence(phraseDifferent)

        assertTrue(seqA.size >= 15)
        val selfSim = AcousticWakeDsp.computeDtwSimilarity(seqA, seqSimilar)
        val diffSim = AcousticWakeDsp.computeDtwSimilarity(seqA, seqDiff)

        assertTrue("Similar acoustic phrase should score high (got $selfSim)", selfSim > 0.85f)
        assertTrue("Distinct frequency phrase should score lower than similar ($diffSim vs $selfSim)", diffSim < selfSim - 0.20f)

        // Length ratio > 2.5x rejected safely
        val veryShort = seqA.take(3)
        assertEquals(0f, AcousticWakeDsp.computeDtwSimilarity(seqA, veryShort), 0.001f)
    }

    @Test
    fun localWakeTemplateStore_persistsAndClearsTemplates() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val file = File(context.cacheDir, "test_wake_templates.json")
        val store = LocalWakeTemplateStore(file)
        store.clearAll()

        val sample = AcousticWakeTemplate(
            phrase = "Hey Humera",
            frames = listOf(floatArrayOf(0.5f, 0.5f, 0f, 0f, 0f, 0f, 0f, 0f))
        )
        store.saveTemplates(listOf(sample))
        val loaded = store.loadTemplates()
        assertEquals(1, loaded.size)
        assertEquals("Hey Humera", loaded[0].phrase)
        assertEquals(8, loaded[0].frames[0].size)

        store.clearAll()
        assertTrue(store.loadTemplates().isEmpty())
    }

    @Test
    fun ttsEngine_immediateInterruptInvalidatesSessionAndClearsSpeakingState() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val tts = HumeraTtsEngine(context)
        val sessionBefore = tts.currentSessionId

        val afterInterrupt = tts.interruptImmediately()

        assertNotEquals(sessionBefore, afterInterrupt)
        assertFalse(tts.isSpeaking.value)
        tts.release()
    }

    @Test
    fun modelConfig_acceptsModernGeminiPrefixesAndOnlyReplacesBlankOrRetiredV1Ids() {
        // Must NOT reject modern Gemini prefixes such as gemini-3.5-*, gemini-3.8-*, gemini-4-hydrogen
        assertEquals("gemini-3.8-flash", HumeraModelConfig.resolveModel(AiProviderType.GEMINI, "gemini-3.8-flash"))
        assertEquals("gemini-3.5-flash-lite", HumeraModelConfig.resolveModel(AiProviderType.GEMINI, "gemini-3.5-flash-lite"))
        assertEquals("gemini-3.1-flash-lite", HumeraModelConfig.resolveModel(AiProviderType.GEMINI, "gemini-3.1-flash-lite"))
        assertEquals("gemini-4-hydrogen", HumeraModelConfig.resolveModel(AiProviderType.GEMINI, "gemini-4-hydrogen"))
        assertEquals("gemini-2.5-pro", HumeraModelConfig.resolveModel(AiProviderType.GEMINI, "models/gemini-2.5-pro"))

        // Blank, malformed, or retired v1.0 models still fall back cleanly
        assertEquals(HumeraModelConfig.DEFAULT_GEMINI_MODEL, HumeraModelConfig.resolveModel(AiProviderType.GEMINI, ""))
        assertEquals(HumeraModelConfig.DEFAULT_GEMINI_MODEL, HumeraModelConfig.resolveModel(AiProviderType.GEMINI, "gemini-1.0-pro"))
        assertEquals(HumeraModelConfig.DEFAULT_GEMINI_MODEL, HumeraModelConfig.resolveModel(AiProviderType.GEMINI, "gemini-pro"))

        assertEquals("llama-3.3-70b-versatile", HumeraModelConfig.resolveModel(AiProviderType.GROQ, "llama-3.3-70b-versatile"))
        assertEquals(
            HumeraModelConfig.FALLBACK_GEMINI_MODEL,
            HumeraModelConfig.fallbackModelFor(AiProviderType.GEMINI, HumeraModelConfig.DEFAULT_GEMINI_MODEL)
        )
    }

    @Test
    fun geminiRestClient_buildsPayloadParsesModelVersionTokensAndStructuredErrors() {
        val payload = GeminiRestClient.buildChatPayload(
            AiChatRequest(
                model = "gemini-2.5-flash",
                systemInstruction = "Be Jarvis.",
                history = listOf(AiTurn("user", "Hi"), AiTurn("assistant", "Hello")),
                userMessage = "What time is it?",
                temperature = 0.6f,
                maxOutputTokens = 1024
            )
        )
        assertEquals(3, payload.getJSONArray("contents").length())
        assertTrue(payload.has("systemInstruction"))

        val sampleRespWithVersion = """
            {
              "candidates": [{"content": {"parts": [{"text": "All systems nominal."}]}}],
              "usageMetadata": {"promptTokenCount": 42, "candidatesTokenCount": 12, "totalTokenCount": 54},
              "modelVersion": "gemini-2.5-flash-001"
            }
        """.trimIndent()
        val parsedWithVersion = GeminiRestClient.parseGenerateResponseFull(sampleRespWithVersion)
        assertEquals("All systems nominal.", parsedWithVersion.text)
        assertEquals(54, parsedWithVersion.usage.totalTokens)
        assertEquals("gemini-2.5-flash-001", parsedWithVersion.actualModelVersion)

        // Never fabricate modelVersion when omitted by server
        val sampleRespNoVersion = """
            {
              "candidates": [{"content": {"parts": [{"text": "No version field."}]}}]
            }
        """.trimIndent()
        val parsedNoVersion = GeminiRestClient.parseGenerateResponseFull(sampleRespNoVersion)
        assertEquals(null, parsedNoVersion.actualModelVersion)

        assertEquals(AiErrorKind.INVALID_API_KEY, GeminiRestClient.mapHttpError(401, """{"error":{"status":"UNAUTHENTICATED","message":"API key invalid"}}""").kind)
        assertEquals(AiErrorKind.PERMISSION_RESTRICTED, GeminiRestClient.mapHttpError(403, """{"error":{"status":"PERMISSION_DENIED","message":"Model access denied in your region"}}""").kind)
        assertEquals(AiErrorKind.INVALID_API_KEY, GeminiRestClient.mapHttpError(403, """{"error":{"status":"PERMISSION_DENIED","message":"API_KEY_INVALID: API key not valid"}}""").kind)
        assertEquals(AiErrorKind.MODEL_NOT_FOUND, GeminiRestClient.mapHttpError(404, """{"error":{"status":"NOT_FOUND","message":"models/gemini-x is not found"}}""").kind)
        assertEquals(AiErrorKind.UNSUPPORTED_OPERATION, GeminiRestClient.mapHttpError(400, """{"error":{"status":"INVALID_ARGUMENT","message":"Model does not support generateContent"}}""").kind)
        assertEquals(AiErrorKind.BAD_REQUEST, GeminiRestClient.mapHttpError(400, """{"error":{"status":"INVALID_ARGUMENT","message":"Invalid temperature"}}""").kind)

        val projectQuotaErr = GeminiRestClient.mapHttpError(429, """{"error":{"status":"RESOURCE_EXHAUSTED","message":"Quota exceeded for quota metric generate_content_free_tier_requests per project"}}""")
        assertEquals(AiErrorKind.QUOTA_EXCEEDED, projectQuotaErr.kind)
        assertTrue(projectQuotaErr.isProjectLevelQuota)

        assertEquals(AiErrorKind.RATE_LIMITED, GeminiRestClient.mapHttpError(429, """{"error":{"status":"RESOURCE_EXHAUSTED","message":"Too many requests per minute"}}""").kind)
        assertEquals(AiErrorKind.MODEL_UNAVAILABLE, GeminiRestClient.mapHttpError(503, """{"error":{"status":"UNAVAILABLE","message":"Model overloaded"}}""").kind)
        assertEquals(AiErrorKind.SERVER_ERROR, GeminiRestClient.mapHttpError(500, """{"error":{"status":"INTERNAL","message":"Internal error"}}""").kind)
    }

    @Test
    fun openAiCompatibleClient_parsesCompletionsAndEnforcesHttpsUrlValidation() {
        val body = """
            {
              "model": "llama-3.3-70b-versatile",
              "choices": [{"message": {"content": "Ready to assist."}}],
              "usage": {"prompt_tokens": 20, "completion_tokens": 10, "total_tokens": 30}
            }
        """.trimIndent()
        val parsed = OpenAiCompatibleRestClient.parseNonStreamingCompletionFull(body)
        assertEquals("Ready to assist.", parsed.text)
        assertEquals(30, parsed.usage.totalTokens)
        assertEquals("llama-3.3-70b-versatile", parsed.actualModelVersion)

        assertEquals(
            AiErrorKind.QUOTA_EXCEEDED,
            OpenAiCompatibleRestClient.mapHttpError(AiProviderType.GROQ, 429, """{"error":{"message":"Insufficient quota"}}""").kind
        )
        assertEquals(
            "https://api.groq.com/openai/v1",
            UrlSecurityValidator.validateHttpsBaseUrl("https://api.groq.com/openai/v1/")
        )

        val blockedUrls = listOf(
            "http://api.openai.com/v1",
            "https://localhost/v1",
            "https://127.0.0.1/v1",
            "https://169.254.169.254/latest/meta-data",
            "https://10.0.0.5/v1",
            "https://192.168.1.10/v1"
        )
        for (bad in blockedUrls) {
            var threw = false
            try {
                UrlSecurityValidator.validateHttpsBaseUrl(bad)
            } catch (_: AiProviderException) {
                threw = true
            }
            assertTrue("Expected UrlSecurityValidator to block $bad", threw)
        }
    }

    @Test
    fun failoverRunner_fallsBackOnTransientErrorAndPreservesCancellation() = runTest {
        val called = mutableListOf<String>()
        val result = AiFailoverRunner.executeWithFailover(
            primary = "primary",
            fallback = "fallback"
        ) { model ->
            called.add(model)
            if (model == "primary") {
                throw AiProviderException(AiErrorKind.RATE_LIMITED, 429, "Rate limited")
            }
            "recovered"
        }
        assertEquals("recovered", result)
        assertEquals(listOf("primary", "fallback"), called)

        var fallbackInvoked = false
        var threwNonTransient = false
        try {
            AiFailoverRunner.executeWithFailover(primary = "p", fallback = "f") { model ->
                if (model == "f") fallbackInvoked = true
                throw AiProviderException(AiErrorKind.BAD_REQUEST, 400, "Invalid argument")
            }
        } catch (_: AiProviderException) {
            threwNonTransient = true
        }
        assertTrue(threwNonTransient)
        assertFalse(fallbackInvoked)

        var cancelled = false
        val job = launch {
            try {
                AiFailoverRunner.executeWithFailover(primary = "p", fallback = "f") {
                    delay(5_000L)
                    "done"
                }
            } catch (e: CancellationException) {
                cancelled = true
                throw e
            }
        }
        delay(50L)
        job.cancel()
        job.join()
        assertTrue(cancelled)
    }

    @Test
    fun taskPlanValidator_rejectsMalformedJsonSupportsClarificationAndEnforcesHighRisk() {
        val malformedInputs = listOf(
            "",
            "{not valid json",
            """{"intent":"single_action","assistant_reply":"Ok","actions":[{"id":"a1","type":"root_device","target":"sys"}]}""",
            """{"intent":"single_action","assistant_reply":"Ok","actions":[{"id":"a1","type":"open_app","target":""}]}"""
        )
        for (badJson in malformedInputs) {
            var threw = false
            try {
                TaskPlanValidator.parseCommandPlanJson(badJson)
            } catch (_: MalformedAiPlanException) {
                threw = true
            }
            assertTrue("Expected MalformedAiPlanException for input: $badJson", threw)
        }

        val clarifyJson = """
            {
              "intent": "clarification_needed",
              "assistant_reply": "Which Rahul would you like me to message?",
              "detected_language": "EN",
              "clarification_question": "Which Rahul should I message?",
              "actions": []
            }
        """.trimIndent()
        val clarifyParsed = TaskPlanValidator.parseCommandPlanJson(clarifyJson)
        assertEquals("clarification_needed", clarifyParsed.taskPlan.intent)
        assertEquals("Which Rahul should I message?", clarifyParsed.clarificationQuestion)

        val multiJson = """
            {
              "intent": "multi_action",
              "assistant_reply": "Drafting message after checking battery.",
              "detected_language": "EN",
              "actions": [
                {"id": "step_1", "type": "check_battery", "target": "", "depends_on": ["non_existent", "step_1"], "risk": "low"},
                {"id": "step_2", "type": "send_message_draft", "target": "Mom", "value": "On my way", "depends_on": ["step_1"], "risk": "low"}
              ]
            }
        """.trimIndent()
        val parsed = TaskPlanValidator.parseCommandPlanJson(multiJson, maxTaskCount = 10)
        assertEquals(2, parsed.taskPlan.actions.size)
        assertTrue(parsed.taskPlan.actions[0].dependsOn.isEmpty())
        assertEquals(listOf("step_1"), parsed.taskPlan.actions[1].dependsOn)
        assertEquals(ActionRisk.HIGH, parsed.taskPlan.actions[1].risk)
    }

    @Test
    fun sensitiveDataGuard_flagsOtpPasswordsAndApiKeys() {
        assertTrue(SensitiveDataGuard.containsSensitiveSecret("Enter your 6-digit OTP verification code"))
        assertTrue(SensitiveDataGuard.containsSensitiveSecret("Account password field"))
        assertTrue(SensitiveDataGuard.containsSensitiveSecret("My Gemini key is AIzaSyD1234567890abcdef"))
        assertFalse(SensitiveDataGuard.containsSensitiveSecret("Open Spotify and play jazz"))
    }

    private fun synthesizeMultiTone(frequenciesHz: List<Double>, durationMs: Int): ShortArray {
        val sampleRate = AcousticWakeDsp.SAMPLE_RATE_HZ
        val count = (sampleRate * durationMs) / 1000
        return ShortArray(count) { i ->
            val t = i.toDouble() / sampleRate
            var v = 0.0
            for (f in frequenciesHz) {
                v += sin(2.0 * PI * f * t)
            }
            ((v / frequenciesHz.size) * 18000.0).toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
        }
    }
}

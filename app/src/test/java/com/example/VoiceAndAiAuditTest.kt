package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.ai.gemini.AiFailoverRunner
import com.example.ai.gemini.HumeraModelConfig
import com.example.ai.gemini.MalformedAiPlanException
import com.example.ai.gemini.TaskPlanValidator
import com.example.core.database.SensitiveDataGuard
import com.example.domain.models.ActionRisk
import com.example.voice.audio.HumeraTtsEngine
import com.example.voice.audio.VoiceControlCommand
import com.example.voice.audio.WakeWordEngine
import com.google.firebase.ai.type.ThinkingLevel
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
    fun modelConfig_sanitizesDeprecatedModelsAndMapsValidThinkingLevels() {
        assertEquals(HumeraModelConfig.PRIMARY_MODEL, HumeraModelConfig.sanitizeModelName("gemini-2.0-flash"))
        assertEquals(HumeraModelConfig.PRIMARY_MODEL, HumeraModelConfig.sanitizeModelName("gemini-1.5-pro"))
        assertEquals(HumeraModelConfig.FALLBACK_MODEL, HumeraModelConfig.sanitizeModelName("gemini-3.5-flash-lite"))
        assertEquals(HumeraModelConfig.ALTERNATE_FLASH_MODEL, HumeraModelConfig.sanitizeModelName("gemini-3.8-flash"))

        assertEquals(ThinkingLevel.LOW, HumeraModelConfig.thinkingLevelForModel(HumeraModelConfig.PRIMARY_MODEL))
        assertEquals(ThinkingLevel.LOW, HumeraModelConfig.thinkingLevelForModel(HumeraModelConfig.ALTERNATE_FLASH_MODEL))
        assertEquals(ThinkingLevel.MINIMAL, HumeraModelConfig.thinkingLevelForModel(HumeraModelConfig.FALLBACK_MODEL))
    }

    @Test
    fun failoverRunner_fallsBackOnPrimaryTimeoutAndTransientError() = runTest {
        val calledModels = mutableListOf<String>()
        val timeoutResult = AiFailoverRunner.executeWithFailover(
            primary = "primary",
            fallback = "fallback",
            primaryTimeoutMs = 50L,
            fallbackTimeoutMs = 500L
        ) { model ->
            calledModels.add(model)
            if (model == "primary") {
                delay(200L)
                "never"
            } else {
                "recovered_after_timeout"
            }
        }
        assertEquals("recovered_after_timeout", timeoutResult)
        assertEquals(listOf("primary", "fallback"), calledModels)

        val transientCalls = mutableListOf<String>()
        val transientResult = AiFailoverRunner.executeWithFailover(
            primary = "primary",
            fallback = "fallback",
            transientChecker = { it.message?.contains("429") == true }
        ) { model ->
            transientCalls.add(model)
            if (model == "primary") {
                throw IllegalStateException("HTTP 429 resource exhausted")
            }
            "recovered_after_429"
        }
        assertEquals("recovered_after_429", transientResult)
        assertEquals(listOf("primary", "fallback"), transientCalls)
    }

    @Test
    fun failoverRunner_doesNotFallbackOnAppCheckOr403AndPreservesCancellation() = runTest {
        assertFalse(AiFailoverRunner.isTransientMessage("HTTP 403 App Check token is invalid"))
        assertFalse(AiFailoverRunner.isTransientMessage("HTTP 400 Invalid thinking level"))
        assertTrue(AiFailoverRunner.isTransientMessage("HTTP 503 Service Unavailable"))
        assertTrue(AiFailoverRunner.isTransientMessage("HTTP 429 Too Many Requests"))

        var fallbackInvoked = false
        var threwAuthError = false
        try {
            AiFailoverRunner.executeWithFailover(
                primary = "primary",
                fallback = "fallback"
            ) { model ->
                if (model == "fallback") fallbackInvoked = true
                throw IllegalStateException("HTTP 403 App Check rejected")
            }
        } catch (_: IllegalStateException) {
            threwAuthError = true
        }
        assertTrue(threwAuthError)
        assertFalse(fallbackInvoked)

        var cancellationPropagated = false
        val job = launch {
            try {
                AiFailoverRunner.executeWithFailover(
                    primary = "primary",
                    fallback = "fallback"
                ) {
                    delay(5_000L)
                    "done"
                }
            } catch (e: CancellationException) {
                cancellationPropagated = true
                throw e
            }
        }
        delay(50L)
        job.cancel()
        job.join()
        assertTrue(cancellationPropagated)
    }

    @Test
    fun taskPlanValidator_rejectsMalformedJsonUnsupportedTypesAndMissingTargets() {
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
    }

    @Test
    fun taskPlanValidator_sanitizesDanglingDependenciesAndEnforcesHighRiskForSensitiveActions() {
        val json = """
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

        val parsed = TaskPlanValidator.parseCommandPlanJson(json, maxTaskCount = 10)
        assertEquals(2, parsed.taskPlan.actions.size)
        assertTrue(parsed.taskPlan.actions[0].dependsOn.isEmpty())
        assertEquals(listOf("step_1"), parsed.taskPlan.actions[1].dependsOn)
        assertEquals(ActionRisk.HIGH, parsed.taskPlan.actions[1].risk)
    }

    @Test
    fun sensitiveDataGuard_flagsOtpAndPasswordStrings() {
        assertTrue(SensitiveDataGuard.containsSensitiveSecret("Enter your 6-digit OTP verification code"))
        assertTrue(SensitiveDataGuard.containsSensitiveSecret("Account password field"))
        assertFalse(SensitiveDataGuard.containsSensitiveSecret("Open Spotify and play jazz"))
    }
}

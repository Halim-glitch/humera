package com.example

import android.content.Context
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import com.example.domain.models.AssistantState
import com.example.floating.overlay.FloatingBubbleController
import com.example.service.HumeraForegroundService
import com.example.service.HumeraServiceBus
import com.example.voice.wakeword.AcousticWakeDsp
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.math.PI
import kotlin.math.sin

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class BackgroundRuntimeAndServiceAuditTest {

    @Test
    fun applicationRuntime_isSingletonAcrossCallersAndRefusesBackgroundEnableWithoutPermissions() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val r1 = HumeraApplication.getRuntime(context)
        val r2 = HumeraApplication.getRuntime(context)
        assertSame(r1, r2)

        // Default Robolectric context has neither RECORD_AUDIO nor Overlay permission granted
        val (ok, msg) = r1.enableBackgroundHumera()
        assertFalse(ok)
        assertTrue(msg.contains("permission", ignoreCase = true))
    }

    @Test
    fun foregroundService_loadsSavedSettingsHandlesPauseResumeAndSurvivesTaskRemoval() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val runtime = HumeraApplication.getRuntime(context)
        runtime.preferencesRepo.updateSettings {
            it.copy(
                backgroundAssistantEnabled = true,
                floatingBubbleEnabled = false,
                voiceActivationEnabled = false
            )
        }

        val startIntent = Intent(context, HumeraForegroundService::class.java).apply {
            action = HumeraForegroundService.ACTION_START
        }
        val controller = Robolectric.buildService(HumeraForegroundService::class.java, startIntent)
            .create()
            .startCommand(0, 1)

        assertTrue(HumeraServiceBus.isForegroundRunning.value)
        assertFalse(HumeraServiceBus.isPaused.value)
        assertTrue(HumeraServiceBus.foregroundServiceTypeLabel.value.isNotBlank())

        // Pause -> Resume
        controller.get().onStartCommand(
            Intent(context, HumeraForegroundService::class.java).apply { action = HumeraForegroundService.ACTION_PAUSE },
            0,
            2
        )
        assertTrue(HumeraServiceBus.isPaused.value)
        assertEquals(AssistantState.PAUSED, HumeraServiceBus.currentState.value)

        controller.get().onStartCommand(
            Intent(context, HumeraForegroundService::class.java).apply { action = HumeraForegroundService.ACTION_RESUME },
            0,
            3
        )
        assertFalse(HumeraServiceBus.isPaused.value)
        assertEquals(AssistantState.IDLE, HumeraServiceBus.currentState.value)

        // Task removed while background assistant enabled keeps service alive
        controller.get().onTaskRemoved(Intent())
        assertTrue(HumeraServiceBus.isForegroundRunning.value)

        // Explicit Stop tears down cleanly
        controller.get().onStartCommand(
            Intent(context, HumeraForegroundService::class.java).apply { action = HumeraForegroundService.ACTION_STOP },
            0,
            4
        )
        assertFalse(HumeraServiceBus.isForegroundRunning.value)
        controller.destroy()
        runtime.preferencesRepo.clearAllPreferences()
    }

    @Test
    fun floatingOrb_updatesStatesAudioLevelExecutionProgressAndLowPowerMode() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val orb = FloatingBubbleController(
            context = context,
            onSingleTap = {},
            onDoubleTap = {},
            onLongPress = {},
            onSwipeDismiss = {},
            onPositionChanged = { _, _ -> },
            overlayPermissionCheck = { true }
        )

        assertTrue(orb.show(68f, 0.9f, 1.0f, true, 24, 320, AssistantState.IDLE))
        assertTrue(orb.isShowing)
        assertFalse(orb.isLowPowerMode)

        orb.updateState(AssistantState.LISTENING)
        orb.updateAudioLevel(0.85f)
        assertEquals(AssistantState.LISTENING, orb.currentAssistantState)

        orb.updateState(AssistantState.EXECUTING)
        orb.updateExecutionProgress(0.6f)
        assertEquals(AssistantState.EXECUTING, orb.currentAssistantState)

        orb.setLowPowerMode(true)
        assertTrue(orb.isLowPowerMode)

        orb.setLowPowerMode(false)
        assertFalse(orb.isLowPowerMode)

        orb.hide()
        assertFalse(orb.isShowing)
    }

    @Test
    fun wakeWordDsp_validatesSampleQualityAndDebouncesDuplicateTriggers() {
        // Silent sample rejected
        val silent = ShortArray(AcousticWakeDsp.SAMPLE_RATE_HZ / 2) { 10 }
        assertFalse(AcousticWakeDsp.evaluateSampleQuality(silent).acceptable)

        // Heavily clipped sample rejected
        val clipped = ShortArray(AcousticWakeDsp.SAMPLE_RATE_HZ / 2) { 32700 }
        assertFalse(AcousticWakeDsp.evaluateSampleQuality(clipped).acceptable)

        // Clean voiced sine wave accepted
        val clean = ShortArray(AcousticWakeDsp.SAMPLE_RATE_HZ / 2) { i ->
            (sin(2.0 * PI * 440.0 * i / AcousticWakeDsp.SAMPLE_RATE_HZ) * 12000).toInt().toShort()
        }
        assertTrue(AcousticWakeDsp.evaluateSampleQuality(clean).acceptable)

        // Cooldown debounce rejects rapid duplicate triggers within 1800ms
        assertTrue(AcousticWakeDsp.shouldAcceptTrigger(0.85f, 0.72f, lastTriggerMs = 0L, nowMs = 3000L))
        assertFalse(AcousticWakeDsp.shouldAcceptTrigger(0.85f, 0.72f, lastTriggerMs = 3000L, nowMs = 3500L))
        assertTrue(AcousticWakeDsp.shouldAcceptTrigger(0.85f, 0.72f, lastTriggerMs = 3000L, nowMs = 5000L))
        // Below threshold rejected
        assertFalse(AcousticWakeDsp.shouldAcceptTrigger(0.55f, 0.72f, lastTriggerMs = 0L, nowMs = 9000L))
    }
}

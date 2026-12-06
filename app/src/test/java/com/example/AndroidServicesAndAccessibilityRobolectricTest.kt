package com.example

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import androidx.test.core.app.ApplicationProvider
import com.example.accessibility.controller.AccessibilityActionBackend
import com.example.accessibility.controller.AccessibilityController
import com.example.core.permissions.PermissionStatusTracker
import com.example.domain.models.AssistantState
import com.example.domain.models.PermissionStatus
import com.example.floating.overlay.FloatingBubbleController
import com.example.screen.capture.ScreenCaptureService
import com.example.screen.capture.ScreenCaptureSessionHolder
import com.example.service.HumeraForegroundService
import com.example.service.HumeraServiceBus
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AndroidServicesAndAccessibilityRobolectricTest {

    @After
    fun tearDown() {
        ScreenCaptureSessionHolder.resetForTest()
    }

    @Test
    fun permissionStatusTracker_reportsDeniedAndNeedsSetupAccurately() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val tracker = PermissionStatusTracker(context)
        val byId = tracker.collectAllStatuses().associateBy { it.id }

        assertEquals(PermissionStatus.NOT_GRANTED, byId["microphone"]?.status)
        assertEquals(PermissionStatus.NOT_GRANTED, byId["camera"]?.status)
        assertEquals(PermissionStatus.NEEDS_SETUP, byId["accessibility"]?.status)
        assertEquals(PermissionStatus.NEEDS_SETUP, byId["overlay"]?.status)
        assertEquals(PermissionStatus.NEEDS_SETUP, byId["screen_capture"]?.status)
    }

    @Test
    fun accessibilityController_handlesDisconnectionAndDynamicTreeRetries() = runTest {
        var connected = false
        var attempts = 0
        val fakeBackend = object : AccessibilityActionBackend {
            override fun isConnected(): Boolean = connected
            override fun clickElementOnce(query: String): Pair<Boolean, String> {
                attempts++
                return if (attempts >= 2) true to "Clicked $query" else false to "Not found yet"
            }
            override fun longClickElementOnce(query: String): Pair<Boolean, String> = false to "Not found"
            override fun typeTextOnce(text: String): Pair<Boolean, String> = true to "Typed"
            override fun scrollDown(): Pair<Boolean, String> = true to "Scrolled down"
            override fun scrollUp(): Pair<Boolean, String> = true to "Scrolled up"
            override fun swipeLeft(): Pair<Boolean, String> = true to "Swiped left"
            override fun swipeRight(): Pair<Boolean, String> = true to "Swiped right"
            override fun swipeUp(): Pair<Boolean, String> = true to "Swiped up"
            override fun swipeDown(): Pair<Boolean, String> = true to "Swiped down"
            override fun tapAt(x: Float, y: Float): Pair<Boolean, String> = true to "Tapped"
            override fun performGlobal(globalAction: Int, label: String): Pair<Boolean, String> = true to label
            override fun inspectCurrentScreen(): String = "Safe UI Tree"
        }

        val controller = AccessibilityController(fakeBackend, maxElementRetries = 3, retryDelayMs = 0L)

        // Disconnected immediately fails without hitting backend
        val disconnectedRes = controller.clickElementWithRetry("Search")
        assertFalse(disconnectedRes.first)
        assertEquals(0, attempts)

        // Connected recovers on attempt 2 (dynamic UI tree)
        connected = true
        val retryRes = controller.clickElementWithRetry("Search")
        assertTrue(retryRes.first)
        assertEquals(2, attempts)

        // Disconnecting mid-retry terminates cleanly
        val disconnectMidwayBackend = object : AccessibilityActionBackend by fakeBackend {
            var count = 0
            override fun isConnected(): Boolean = count == 0
            override fun clickElementOnce(query: String): Pair<Boolean, String> {
                count++
                return false to "Missing"
            }
        }
        val midwayController = AccessibilityController(disconnectMidwayBackend, maxElementRetries = 3, retryDelayMs = 0L)
        val midwayRes = midwayController.clickElementWithRetry("Submit")
        assertFalse(midwayRes.first)
        assertTrue(midwayRes.second.contains("disconnected", ignoreCase = true))
    }

    @Test
    fun screenCapture_detectsSecureBlackoutAndTerminatesSafelyWithoutConsent() {
        val blackBitmap = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888).apply {
            eraseColor(Color.BLACK)
        }
        val contentBitmap = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888).apply {
            eraseColor(Color.CYAN)
        }
        assertTrue(ScreenCaptureSessionHolder.isFrameLikelySecureBlackout(blackBitmap))
        assertFalse(ScreenCaptureSessionHolder.isFrameLikelySecureBlackout(contentBitmap))
        blackBitmap.recycle()
        contentBitmap.recycle()

        val startWithoutConsent = Intent(ApplicationProvider.getApplicationContext(), ScreenCaptureService::class.java).apply {
            action = ScreenCaptureService.ACTION_START
        }
        val controller = Robolectric.buildService(ScreenCaptureService::class.java, startWithoutConsent)
            .create()
            .startCommand(0, 1)

        assertFalse(ScreenCaptureSessionHolder.isProjectionActive.value)
        assertNotNull(ScreenCaptureSessionHolder.lastTerminationReason.value)

        val stopIntent = Intent(ApplicationProvider.getApplicationContext(), ScreenCaptureService::class.java).apply {
            action = ScreenCaptureService.ACTION_STOP
        }
        controller.get().onStartCommand(stopIntent, 0, 2)
        controller.destroy()

        assertFalse(ScreenCaptureSessionHolder.isProjectionActive.value)
        assertEquals(null, ScreenCaptureSessionHolder.activeService)
    }

    @Test
    fun floatingBubbleController_preventsDuplicatesRefusesWithoutPermissionAndCleansUpOnHide() {
        val context = ApplicationProvider.getApplicationContext<Context>()

        val deniedController = FloatingBubbleController(
            context = context,
            onSingleTap = {},
            onDoubleTap = {},
            onLongPress = {},
            onSwipeDismiss = {},
            onPositionChanged = { _, _ -> },
            overlayPermissionCheck = { false }
        )
        assertFalse(deniedController.show(64f, 0.9f, 1.0f, true, 16, 200, AssistantState.IDLE))
        assertFalse(deniedController.isShowing)

        val allowedController = FloatingBubbleController(
            context = context,
            onSingleTap = {},
            onDoubleTap = {},
            onLongPress = {},
            onSwipeDismiss = {},
            onPositionChanged = { _, _ -> },
            overlayPermissionCheck = { true }
        )
        assertTrue(allowedController.show(64f, 0.9f, 1.0f, true, 16, 200, AssistantState.IDLE))
        assertTrue(allowedController.isShowing)
        assertEquals(AssistantState.IDLE, allowedController.currentAssistantState)

        // Second show updates existing bubble rather than creating duplicate overlay
        assertTrue(allowedController.show(72f, 0.85f, 1.2f, true, 16, 200, AssistantState.LISTENING))
        assertTrue(allowedController.isShowing)
        assertEquals(AssistantState.LISTENING, allowedController.currentAssistantState)

        allowedController.updateState(AssistantState.ERROR)
        assertEquals(AssistantState.ERROR, allowedController.currentAssistantState)

        allowedController.hide()
        assertFalse(allowedController.isShowing)
        assertEquals(null, allowedController.currentAssistantState)
    }

    @Test
    fun foregroundService_handlesStartPauseStopAndDestroyLifecycleCleanly() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val startIntent = Intent(context, HumeraForegroundService::class.java).apply {
            action = HumeraForegroundService.ACTION_START
        }

        val controller = Robolectric.buildService(HumeraForegroundService::class.java, startIntent)
            .create()
            .startCommand(0, 1)

        assertTrue(HumeraServiceBus.isForegroundRunning.value)
        assertFalse(HumeraServiceBus.isPaused.value)

        // Toggle pause
        val pauseIntent = Intent(context, HumeraForegroundService::class.java).apply {
            action = HumeraForegroundService.ACTION_TOGGLE_PAUSE
        }
        controller.get().onStartCommand(pauseIntent, 0, 2)
        assertTrue(HumeraServiceBus.isPaused.value)
        assertEquals(AssistantState.PAUSED, HumeraServiceBus.currentState.value)

        // Null-intent process recreation under START_STICKY keeps service running cleanly
        controller.get().onStartCommand(null, 0, 3)
        assertTrue(HumeraServiceBus.isForegroundRunning.value)

        // Explicit stop cleans up state and overlay
        val stopIntent = Intent(context, HumeraForegroundService::class.java).apply {
            action = HumeraForegroundService.ACTION_STOP
        }
        controller.get().onStartCommand(stopIntent, 0, 4)
        assertFalse(HumeraServiceBus.isForegroundRunning.value)
        assertFalse(HumeraServiceBus.isWakeStandbyActive.value)

        controller.destroy()
        assertFalse(HumeraServiceBus.isForegroundRunning.value)
    }
}

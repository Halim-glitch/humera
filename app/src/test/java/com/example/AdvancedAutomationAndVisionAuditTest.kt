package com.example

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ApplicationProvider
import com.example.accessibility.controller.AccessibilityActionBackend
import com.example.accessibility.controller.AccessibilityController
import com.example.ai.gemini.TaskPlanValidator
import com.example.automation.orchestrator.AndroidActionExecutorGateway
import com.example.automation.orchestrator.AutomationLogSink
import com.example.automation.orchestrator.TaskOrchestrator
import com.example.automation.planner.FastPathRoute
import com.example.automation.planner.NaturalCommandPlanner
import com.example.core.database.AutomationLogEntity
import com.example.device.AppCapabilityRegistry
import com.example.device.AppResolutionStatus
import com.example.device.DeviceControlManager
import com.example.device.InstalledAppManager
import com.example.device.UnlockPendingTaskManager
import com.example.domain.models.ActionRisk
import com.example.domain.models.AutomationLatencyMetrics
import com.example.domain.models.ElementBounds
import com.example.domain.models.FusedScreenSnapshot
import com.example.domain.models.HumeraSettings
import com.example.domain.models.InstalledAppInfo
import com.example.domain.models.InteractiveUiElement
import com.example.domain.models.PendingUnlockTask
import com.example.domain.models.PlannedAction
import com.example.domain.models.ScreenContext
import com.example.domain.models.ScreenVisionState
import com.example.domain.models.ScreenVisionStatus
import com.example.domain.models.StepExecutionStatus
import com.example.domain.models.TaskExecutionState
import com.example.domain.models.TaskPlan
import com.example.domain.models.UiElementRole
import com.example.domain.models.UnlockResumeState
import com.example.domain.models.VisualUiElement
import com.example.screen.vision.DuplicateSubmissionGuard
import com.example.screen.vision.ElementMatchSource
import com.example.screen.vision.ScreenContextFusionEngine
import com.example.ui.automation.AutomationScreen
import com.example.ui.settings.ScreenVisionSettingsSection
import com.example.ui.theme.HumeraTheme
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.Collections

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AdvancedAutomationAndVisionAuditTest {

    @get:Rule
    val composeRule = createComposeRule()

    private class FakeAccessibilityBackend(
        var connected: Boolean = true,
        var currentContext: ScreenContext = ScreenContext(),
        var lockActionResult: Boolean = true,
        var clickHandler: (String) -> Boolean = { false },
        var synonymClickHandler: (List<String>) -> Pair<Boolean, String> = { false to "not found" },
        var tapHandler: (Float, Float) -> Boolean = { _, _ -> true },
        var setTextHandler: (String) -> Boolean = { true },
        var focusHandler: (String) -> Boolean = { true },
        var enterHandler: () -> Boolean = { true }
    ) : AccessibilityActionBackend {
        val tappedCoordinates = mutableListOf<Pair<Float, Float>>()
        val clickedQueries = mutableListOf<String>()

        override fun isConnected(): Boolean = connected
        override fun clickElementOnce(query: String): Pair<Boolean, String> {
            clickedQueries.add(query)
            val ok = clickHandler(query)
            return ok to if (ok) "Clicked $query" else "Not found: $query"
        }
        override fun clickBySynonymsOnce(queries: List<String>): Pair<Boolean, String> = synonymClickHandler(queries)
        override fun longClickElementOnce(query: String): Pair<Boolean, String> = true to "Long clicked $query"
        override fun typeTextOnce(text: String): Pair<Boolean, String> {
            val ok = setTextHandler(text)
            return ok to if (ok) "Typed" else "Failed"
        }
        override fun focusElementOnce(query: String): Pair<Boolean, String> {
            val ok = focusHandler(query)
            return ok to if (ok) "Focused $query" else "Focus failed"
        }
        override fun pressEnterOnce(): Pair<Boolean, String> {
            val ok = enterHandler()
            return ok to if (ok) "Pressed Enter" else "Enter failed"
        }
        override fun scrollDown(): Pair<Boolean, String> = true to "Scrolled down"
        override fun scrollUp(): Pair<Boolean, String> = true to "Scrolled up"
        override fun swipeLeft(): Pair<Boolean, String> = true to "Swiped left"
        override fun swipeRight(): Pair<Boolean, String> = true to "Swiped right"
        override fun swipeUp(): Pair<Boolean, String> = true to "Swiped up"
        override fun swipeDown(): Pair<Boolean, String> = true to "Swiped down"
        override fun tapAt(x: Float, y: Float): Pair<Boolean, String> {
            tappedCoordinates.add(x to y)
            val ok = tapHandler(x, y)
            return ok to if (ok) "Tapped ($x,$y)" else "Tap failed"
        }
        override fun performGlobal(globalAction: Int, label: String): Pair<Boolean, String> = true to label
        override fun inspectCurrentScreen(): String = currentContext.toPromptSummary()
        override fun extractScreenContext(): ScreenContext? = currentContext
        override fun lockScreenGlobal(): Pair<Boolean, String> =
            lockActionResult to if (lockActionResult) "Locked via Accessibility" else "Lock unavailable"
    }

    private class RecordingLogSink : AutomationLogSink {
        val logs = Collections.synchronizedList(mutableListOf<AutomationLogEntity>())
        override suspend fun record(log: AutomationLogEntity) {
            logs.add(log)
        }
    }

    // 1. MULTILINGUAL INTENT PARSING & WORKFLOW GENERATION
    @Test
    fun naturalCommandPlanner_parsesMultilingualChatGptInstagramLockUnlockVisionAndEmergencyStop() {
        val stopRoute = NaturalCommandPlanner.tryPlan("Hey Humera, sab band karo")
        assertTrue(stopRoute is FastPathRoute.EmergencyStop)

        val lockRoute = NaturalCommandPlanner.tryPlan("Humera phone lock karo aur standby mode mein jao")
        assertTrue(lockRoute is FastPathRoute.LockDevice)
        assertTrue((lockRoute as FastPathRoute.LockDevice).enterStandby)

        val unlockResume = NaturalCommandPlanner.tryPlan("Unlock screen ke baad ChatGPT kholo")
        assertTrue(unlockResume is FastPathRoute.UnlockAndResume)
        assertEquals("ChatGPT kholo", (unlockResume as FastPathRoute.UnlockAndResume).postUnlockCommand)

        val visionRoute = NaturalCommandPlanner.tryPlan("Hey Humera, screen par kya dikh raha hai detail mein samjhao")
        assertTrue(visionRoute is FastPathRoute.ScreenVisionQuery)
        assertTrue((visionRoute as FastPathRoute.ScreenVisionQuery).detailed)

        val chatGptRoute = NaturalCommandPlanner.tryPlan(
            "ChatGPT kholo aur message bhejo: Mere business ke liye marketing strategy banao"
        )
        assertTrue(chatGptRoute is FastPathRoute.PlannedAutomation)
        val chatPlan = (chatGptRoute as FastPathRoute.PlannedAutomation).plan
        assertEquals(6, chatPlan.actions.size)
        assertEquals("open_app", chatPlan.actions[0].type)
        assertEquals("ChatGPT", chatPlan.actions[0].target)
        assertEquals("set_text", chatPlan.actions[3].type)
        assertTrue(chatPlan.actions[3].value.contains("marketing strategy"))
        assertEquals("send_chat_message", chatPlan.actions[4].type)
        assertEquals("verify_action", chatPlan.actions[5].type)

        val instaRoute = NaturalCommandPlanner.tryPlan(
            "Instagram kholo, rahul_dev ko search karo, profile open karo aur follow kar do"
        )
        assertTrue(instaRoute is FastPathRoute.PlannedAutomation)
        val igPlan = (instaRoute as FastPathRoute.PlannedAutomation).plan
        assertTrue(igPlan.actions.any { it.type == "open_app" && it.target == "Instagram" })
        assertTrue(igPlan.actions.any { it.type == "set_text" && it.value == "rahul_dev" })
        val followStep = igPlan.actions.first { it.target == "Follow" && it.type == "click_element" }
        assertEquals(ActionRisk.HIGH, followStep.risk)

        val ytRoute = NaturalCommandPlanner.tryPlan("Open YouTube and search Kotlin coroutines")
        assertTrue(ytRoute is FastPathRoute.PlannedAutomation)
        assertTrue((ytRoute as FastPathRoute.PlannedAutomation).plan.actions.any { it.type == "press_enter" })
    }

    // 2. VISION JSON PARSING & EXTENDED ACTION SCHEMA VALIDATION
    @Test
    fun taskPlanValidator_parsesVisualElementsAndExtendedActionTypes() {
        val visionJson = """
            {
              "app_name": "ChatGPT",
              "summary": "ChatGPT conversation screen with message input and send arrow.",
              "visible_elements": ["Message ChatGPT", "Send prompt"],
              "suggested_action": "Type your prompt and tap Send",
              "visual_elements": [
                {
                  "label": "Send prompt",
                  "role": "button",
                  "visual_hint": "White upward arrow icon on bottom right",
                  "box_2d": [880, 860, 960, 970],
                  "confidence": 0.94
                },
                {
                  "label": "Message ChatGPT",
                  "role": "input",
                  "visual_hint": "Rounded input box at bottom",
                  "box_2d": [880, 50, 960, 840],
                  "confidence": 0.91
                }
              ]
            }
        """.trimIndent()

        val parsedVision = TaskPlanValidator.parseVisionAnalysisJson(visionJson)
        assertEquals("ChatGPT", parsedVision.appName)
        assertEquals(2, parsedVision.visualElements.size)
        val sendEl = parsedVision.visualElements[0]
        assertEquals(UiElementRole.BUTTON, sendEl.role)
        assertEquals(860, sendEl.normalizedLeft)
        assertEquals(880, sendEl.normalizedTop)
        assertEquals(970, sendEl.normalizedRight)
        assertEquals(960, sendEl.normalizedBottom)
        assertTrue(sendEl.hasValidNormalizedBox)

        val planJson = """
            {
              "intent": "multi_action",
              "language": "en",
              "assistant_reply": "Sending message and locking phone.",
              "actions": [
                {"id": "s1", "type": "open_app", "target": "ChatGPT"},
                {"id": "s2", "type": "focus_element", "target": "Message", "depends_on": ["s1"]},
                {"id": "s3", "type": "send_chat_message", "target": "Send", "value": "Hi", "depends_on": ["s2"]},
                {"id": "s4", "type": "lock_screen", "target": "device", "depends_on": ["s3"]}
              ]
            }
        """.trimIndent()
        val parsedPlan = TaskPlanValidator.parseCommandPlanJson(planJson)
        assertEquals(4, parsedPlan.taskPlan.actions.size)
        assertEquals("accessibility", parsedPlan.taskPlan.actions[3].permissionRequired)
    }

    // 3. APP CAPABILITY REGISTRY & RESOLUTION DIAGNOSTICS
    @Test
    fun appCapabilityRegistry_resolvesPopularAppsAndReportsMissingAppHonestly() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val manager = InstalledAppManager(ctx)

        val chatProfile = AppCapabilityRegistry.findProfile("gpt")
        assertNotNull(chatProfile)
        assertEquals("ChatGPT", chatProfile?.canonicalName)
        assertTrue(chatProfile?.sendButtonHints?.contains("Send prompt") == true)

        val instaProfile = AppCapabilityRegistry.findProfile("insta")
        assertEquals("Instagram", instaProfile?.canonicalName)

        val missingOutcome = manager.resolveAppWithDiagnostics(
            query = "NonExistentHyperApp999",
            apps = emptyList(),
            aliases = emptyMap()
        )
        assertEquals(AppResolutionStatus.NOT_INSTALLED, missingOutcome.status)
        assertTrue(missingOutcome.message.contains("not found", ignoreCase = true))
    }

    // 4. LAYER C FUSION ENGINE: SEMANTIC-FIRST, VISUAL FALLBACK, COORD CLAMPING & FRESHNESS
    @Test
    fun screenContextFusionEngine_prefersAccessibilitySemanticMatchesAndFallsBackToVisualBounds() {
        val fusion = ScreenContextFusionEngine(defaultMaxAgeMs = 10_000L)
        val now = 1_750_000_000_000L

        val a11yContext = ScreenContext(
            packageName = "com.openai.chatgpt",
            applicationName = "ChatGPT",
            screenTitle = "New chat",
            visibleText = listOf("Message ChatGPT"),
            interactiveElements = listOf(
                InteractiveUiElement(
                    label = "Message ChatGPT",
                    isClickable = true,
                    isEditable = true,
                    bounds = ElementBounds(60, 2100, 880, 2240),
                    role = UiElementRole.TEXT_FIELD
                )
            ),
            isKeyboardVisible = true,
            screenWidthPx = 1080,
            screenHeightPx = 2400,
            timestamp = now
        )
        val visualSendButton = VisualUiElement(
            label = "Send prompt",
            role = UiElementRole.BUTTON,
            visualHint = "White arrow icon bottom right",
            normalizedLeft = 860,
            normalizedTop = 880,
            normalizedRight = 970,
            normalizedBottom = 960,
            confidence = 0.92f
        )

        val snapshot = fusion.fuse(
            accessibilityContext = a11yContext,
            rawVisualElements = listOf(visualSendButton),
            screenWidthPx = 1080,
            screenHeightPx = 2400,
            nowMs = now
        )

        // Semantic match hits Layer A Accessibility first
        val inputMatch = fusion.matchTargetElement(
            query = "Message",
            snapshot = snapshot,
            preferredRole = UiElementRole.TEXT_FIELD,
            nowMs = now + 500L
        )
        assertNotNull(inputMatch)
        assertEquals(ElementMatchSource.ACCESSIBILITY_SEMANTIC, inputMatch?.source)

        // Unlabeled icon falls back to Layer B Visual mapped pixel bounds
        val sendMatch = fusion.matchTargetElement(
            query = "send",
            snapshot = snapshot,
            preferredRole = UiElementRole.BUTTON,
            nowMs = now + 500L
        )
        assertNotNull(sendMatch)
        assertEquals(ElementMatchSource.VISUAL_COORDINATE, sendMatch?.source)
        assertTrue(sendMatch!!.bounds.isValid)
        assertTrue(sendMatch.bounds.left in 900..940)
        assertTrue(sendMatch.bounds.right <= 1080)
        assertTrue(sendMatch.bounds.bottom <= 2400)

        // Stale snapshot is strictly rejected
        val staleMatch = fusion.matchTargetElement(
            query = "send",
            snapshot = snapshot,
            nowMs = now + 25_000L
        )
        assertNull(staleMatch)
        assertNull(fusion.getFreshSnapshot(nowMs = now + 25_000L))
    }

    // 5. PERCEPTUAL FRAME HASHING & DUPLICATE FRAME DEDUPLICATION
    @Test
    fun screenContextFusionEngine_computesPerceptualHashAndDetectsSimilarVsDifferentFrames() {
        val frameA = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888)
        val frameB = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888)
        val frameC = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888)

        for (y in 0 until 64) {
            for (x in 0 until 64) {
                val colorA = if (x < 32) Color.WHITE else Color.BLACK
                val colorC = if (y < 32) Color.BLACK else Color.WHITE
                frameA.setPixel(x, y, colorA)
                frameB.setPixel(x, y, colorA)
                frameC.setPixel(x, y, colorC)
            }
        }

        val hashA = ScreenContextFusionEngine.computeFramePerceptualHash(frameA)
        val hashB = ScreenContextFusionEngine.computeFramePerceptualHash(frameB)
        val hashC = ScreenContextFusionEngine.computeFramePerceptualHash(frameC)

        assertTrue(ScreenContextFusionEngine.isFrameSimilar(hashA, hashB))
        assertFalse(ScreenContextFusionEngine.isFrameSimilar(hashA, hashC))

        frameA.recycle()
        frameB.recycle()
        frameC.recycle()
    }

    // 6. POST-ACTION VERIFICATION & DUPLICATE SUBMISSION GUARD
    @Test
    fun postActionVerificationAndDuplicateSubmissionGuard_workAccurately() {
        val fusion = ScreenContextFusionEngine()

        val beforeFollow = ScreenContext(
            packageName = "com.instagram.android",
            applicationName = "Instagram",
            visibleText = listOf("rahul_dev", "Follow"),
            interactiveElements = listOf(InteractiveUiElement(label = "Follow", isClickable = true))
        )
        val afterFollow = ScreenContext(
            packageName = "com.instagram.android",
            applicationName = "Instagram",
            visibleText = listOf("rahul_dev", "Following"),
            interactiveElements = listOf(InteractiveUiElement(label = "Following", isClickable = true))
        )
        val followVerify = fusion.verifyPostActionTransition("click_element", "Follow", "rahul_dev", beforeFollow, afterFollow)
        assertTrue(followVerify.verified)
        assertTrue(followVerify.reason.contains("Following"))

        val unchangedVerify = fusion.verifyPostActionTransition("click_element", "Submit", "", beforeFollow, beforeFollow)
        assertFalse(unchangedVerify.verified)

        val guard = DuplicateSubmissionGuard(windowMs = 15_000L)
        val fp = guard.buildFingerprint("com.openai.chatgpt", "send_chat_message", "Hello  World")
        assertFalse(guard.isDuplicate(fp, nowMs = 1_000L))
        guard.recordCommitted(fp, nowMs = 1_000L)
        assertTrue(guard.isDuplicate(fp, nowMs = 5_000L))
        assertFalse(guard.isDuplicate(fp, nowMs = 20_000L))
    }

    // 7. DYNAMIC UI RECOVERY (VISUAL FALLBACK TAP + DUPLICATE GUARD + LATENCY TELEMETRY)
    @Test
    fun taskOrchestrator_recoversMissingAccessibilityLabelViaVisualCoordinatesAndPreventsDuplicateSend() = runTest {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val fusion = ScreenContextFusionEngine()
        val now = System.currentTimeMillis()

        val beforeCtx = ScreenContext(
            packageName = "com.openai.chatgpt",
            applicationName = "ChatGPT",
            visibleText = listOf("Hello Humera"),
            interactiveElements = listOf(
                InteractiveUiElement(label = "Hello Humera", isEditable = true, isClickable = true)
            ),
            screenWidthPx = 1080,
            screenHeightPx = 2400,
            timestamp = now
        )
        val afterCtx = ScreenContext(
            packageName = "com.openai.chatgpt",
            applicationName = "ChatGPT",
            visibleText = listOf("Hello Humera", "Thinking..."),
            interactiveElements = listOf(
                InteractiveUiElement(label = "", isEditable = true, isClickable = true)
            ),
            screenWidthPx = 1080,
            screenHeightPx = 2400,
            timestamp = now + 100L
        )

        val backend = FakeAccessibilityBackend(
            connected = true,
            currentContext = beforeCtx,
            clickHandler = { false }, // Accessibility label missing!
            synonymClickHandler = { false to "no labeled send node" }
        )
        backend.tapHandler = { _, _ ->
            backend.currentContext = afterCtx
            true
        }

        // Pre-populate fused snapshot with Layer B visual bounding box for the unlabeled Send icon
        fusion.fuse(
            accessibilityContext = beforeCtx,
            rawVisualElements = listOf(
                VisualUiElement(
                    label = "Send prompt",
                    role = UiElementRole.BUTTON,
                    normalizedLeft = 880,
                    normalizedTop = 900,
                    normalizedRight = 960,
                    normalizedBottom = 960,
                    confidence = 0.95f
                )
            ),
            screenWidthPx = 1080,
            screenHeightPx = 2400,
            nowMs = now
        )

        val a11yController = AccessibilityController(backend)
        val gateway = AndroidActionExecutorGateway(
            deviceControl = DeviceControlManager(ctx),
            appManager = InstalledAppManager(ctx),
            accessibilityController = a11yController,
            onOpenCameraRequested = {},
            onAnalyzeScreenRequested = { true to "Analyzed" },
            fusionEngine = fusion
        )

        val logs = RecordingLogSink()
        val orchestrator = TaskOrchestrator(gateway, logs, uiStepSettleDelayMs = 0L, baseRetryBackoffMs = 0L)

        val plan = TaskPlan(
            taskId = "task_visual_recovery",
            intent = "multi_action",
            summary = "Send once via visual fallback",
            actions = listOf(
                PlannedAction("send_1", "send_chat_message", "Send", value = "Hello Humera", risk = ActionRisk.LOW)
            )
        )

        val job = orchestrator.executePlan(
            scope = this,
            plan = plan,
            prompt = "Send Hello Humera",
            settings = HumeraSettings(confirmSensitiveActions = false, retryCount = 0),
            installedApps = emptyList(),
            aliases = emptyMap()
        ) {}
        job.join()

        assertEquals(StepExecutionStatus.COMPLETED, orchestrator.executionState.value.actions[0].status)
        assertTrue("Visual fallback must tap real pixel center", backend.tappedCoordinates.isNotEmpty())
        assertNotNull(orchestrator.executionState.value.latencyMetrics)

        // Second identical send within window is blocked by DuplicateSubmissionGuard (no double tap!)
        val duplicateOutcome = gateway.executeAndVerify(
            PlannedAction("send_2", "send_chat_message", "Send", value = "Hello Humera", risk = ActionRisk.LOW),
            installedApps = emptyList(),
            aliases = emptyMap()
        )
        assertTrue(duplicateOutcome.success)
        assertTrue(duplicateOutcome.note.contains("already submitted", ignoreCase = true))
        assertEquals(1, backend.tappedCoordinates.size)
    }

    // 8. UNLOCK PENDING TASK MANAGER (RESUME, EXPIRY, CANCELLATION)
    @Test
    fun unlockPendingTaskManager_resumesValidTaskExpiresStaleAndHandlesCancel() {
        val manager = UnlockPendingTaskManager(defaultExpiryMs = 30_000L)

        val queued = manager.queuePendingTask("Open ChatGPT", nowMs = 10_000L)
        assertEquals(UnlockResumeState.WAITING_FOR_USER_AUTH, manager.resumeState.value)
        assertEquals(queued.id, manager.pendingTask.value?.id)

        // Unlock within expiry consumes once and clears pending slot
        val resumed = manager.consumePendingTaskOnUnlock(nowMs = 20_000L)
        assertNotNull(resumed)
        assertEquals("Open ChatGPT", resumed?.commandText)
        assertEquals(UnlockResumeState.RESUMED, manager.resumeState.value)
        assertNull(manager.consumePendingTaskOnUnlock(nowMs = 21_000L))

        // Expiry check
        manager.queuePendingTask("Open YouTube", nowMs = 50_000L, expiryMs = 10_000L)
        assertNull(manager.consumePendingTaskOnUnlock(nowMs = 65_000L))
        assertEquals(UnlockResumeState.EXPIRED, manager.resumeState.value)

        // Explicit cancellation
        manager.queuePendingTask("Open Chrome", nowMs = 70_000L)
        manager.markCancelled("User pressed cancel")
        assertNull(manager.pendingTask.value)
        assertEquals(UnlockResumeState.CANCELLED, manager.resumeState.value)
    }

    // 9. SUPPORTED ANDROID LOCK FLOW (ACCESSIBILITY PREFERRED + HONEST FAILURE GUIDANCE)
    @Test
    fun deviceControlManager_locksViaAccessibilityFirstAndReportsHonestErrorWhenUnavailable() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val deviceControl = DeviceControlManager(ctx)

        val connectedBackend = FakeAccessibilityBackend(connected = true, lockActionResult = true)
        val (lockedOk, lockedMsg) = deviceControl.lockDevice(AccessibilityController(connectedBackend))
        assertTrue(lockedOk)
        assertTrue(lockedMsg.contains("Accessibility", ignoreCase = true))

        val disconnectedBackend = FakeAccessibilityBackend(connected = false, lockActionResult = false)
        val (failedOk, failedMsg) = deviceControl.lockDevice(AccessibilityController(disconnectedBackend))
        assertFalse(failedOk)
        assertTrue(failedMsg.contains("Enable Humera Accessibility Service", ignoreCase = true))

        assertTrue(deviceControl.getCurrentTimeDateSummary().contains("It is"))
        assertTrue(deviceControl.getNetworkStatusSummary().isNotBlank())
    }

    // 10. COMPOSE UI RENDERING TESTS: AUTOMATION CONTROL CENTER & SCREEN VISION SETTINGS
    @Test
    fun automationControlCenter_displaysEmergencyStopVisionStatusPendingUnlockAndLatency() {
        var emergencyTriggered = false
        var cancelUnlockTriggered = false

        val state = TaskExecutionState(
            taskId = "t1",
            prompt = "ChatGPT kholo aur hello bhejo",
            currentVoiceCommand = "ChatGPT kholo aur hello bhejo",
            lastActionResultNote = "Verified message submission",
            isRunning = true,
            actions = listOf(
                PlannedAction("s1", "open_app", "ChatGPT", label = "Open ChatGPT", status = StepExecutionStatus.COMPLETED),
                PlannedAction("s2", "send_chat_message", "Send", label = "Send message", status = StepExecutionStatus.RUNNING)
            ),
            latencyMetrics = AutomationLatencyMetrics(
                intentParsingMs = 12L,
                actionExecutionMs = 180L,
                totalTaskCompletionMs = 240L
            )
        )

        composeRule.setContent {
            HumeraTheme {
                AutomationScreen(
                    taskState = state,
                    automationLogs = emptyList(),
                    isAccessibilityConnected = true,
                    isScreenProjectionActive = true,
                    onRunMultiCommand = {},
                    onCancelTasks = {},
                    onOpenAccessibilitySettings = {},
                    onRequestScreenVision = {},
                    onClearLogs = {},
                    screenVisionStatus = ScreenVisionStatus(
                        state = ScreenVisionState.ACTIVE,
                        capturedAppLabel = "ChatGPT",
                        framesCapturedCount = 14,
                        skippedIdenticalFramesCount = 9,
                        adaptiveIntervalMs = 2500L
                    ),
                    fusedScreenSnapshot = FusedScreenSnapshot(
                        packageName = "com.openai.chatgpt",
                        applicationName = "ChatGPT",
                        screenTitle = "New chat"
                    ),
                    pendingUnlockTask = PendingUnlockTask(
                        id = "u1",
                        commandText = "Open Chrome"
                    ),
                    onEmergencyStop = { emergencyTriggered = true },
                    onCancelPendingUnlockTask = { cancelUnlockTriggered = true }
                )
            }
        }

        composeRule.onNodeWithTag("automation_emergency_stop").assertIsDisplayed().performClick()
        assertTrue(emergencyTriggered)

        composeRule.onNodeWithTag("automation_screen_vision_card").assertIsDisplayed()
        composeRule.onNodeWithTag("pending_unlock_task_card").assertIsDisplayed()
        composeRule.onNodeWithTag("cancel_pending_unlock_button").performClick()
        assertTrue(cancelUnlockTriggered)
    }

    @Test
    fun screenVisionSettingsSection_togglesPrivacyControlsAndDeviceAdminButton() {
        var settings = HumeraSettings()
        var adminRequested = false

        composeRule.setContent {
            HumeraTheme {
                Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                    ScreenVisionSettingsSection(
                        settings = settings,
                        screenVisionStatus = ScreenVisionStatus(
                            state = ScreenVisionState.OFF,
                            framesCapturedCount = 0,
                            skippedIdenticalFramesCount = 0
                        ),
                        fusedScreenSnapshot = null,
                        latestScreenContext = null,
                        isAccessibilityConnected = false,
                        isScreenProjectionActive = false,
                        isDeviceAdminLockActive = false,
                        onUpdateSettings = { transform -> settings = transform(settings) },
                        onRequestScreenVision = {},
                        onPauseScreenVision = {},
                        onResumeScreenVision = {},
                        onStopScreenVision = {},
                        onToggleLiveScreenVision = {},
                        onOpenAccessibilitySettings = {},
                        onRequestActivateDeviceAdmin = { adminRequested = true },
                        onDeactivateDeviceAdmin = {}
                    )
                }
            }
        }

        composeRule.onNodeWithTag("screen_vision_settings_section").assertIsDisplayed()
        composeRule.onNodeWithTag("toggle_allow_ai_screenshot").performScrollTo().performClick()
        assertFalse(settings.allowAiScreenshotProcessing)

        composeRule.onNodeWithTag("toggle_lock_screen_assistant").performScrollTo().performClick()
        assertTrue(settings.lockScreenAssistantEnabled)

        composeRule.onNodeWithTag("settings_activate_device_admin").performScrollTo().performClick()
        assertTrue(adminRequested)
    }
}

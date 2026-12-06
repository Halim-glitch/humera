package com.example.automation.orchestrator

import android.util.Log
import android.view.KeyEvent
import com.example.accessibility.controller.AccessibilityController
import com.example.core.database.AutomationLogDao
import com.example.core.database.AutomationLogEntity
import com.example.core.diagnostics.DiagnosticEventType
import com.example.core.diagnostics.HumeraDiagnosticsLogger
import com.example.device.AppCapabilityRegistry
import com.example.device.AppResolutionStatus
import com.example.device.DeviceControlManager
import com.example.device.InstalledAppManager
import com.example.domain.models.ActionRisk
import com.example.domain.models.AutomationLatencyMetrics
import com.example.domain.models.ElementBounds
import com.example.domain.models.HumeraSettings
import com.example.domain.models.InstalledAppInfo
import com.example.domain.models.PlannedAction
import com.example.domain.models.ScreenContext
import com.example.domain.models.StepExecutionStatus
import com.example.domain.models.TaskExecutionState
import com.example.domain.models.TaskPlan
import com.example.domain.models.UiElementRole
import com.example.screen.vision.ElementMatchSource
import com.example.screen.vision.ScreenContextFusionEngine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeout
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs

private const val TAG = "TaskOrchestrator"

data class ActionExecutionOutcome(
    val success: Boolean,
    val verified: Boolean,
    val note: String
)

interface ActionExecutorGateway {
    suspend fun executeAndVerify(
        action: PlannedAction,
        installedApps: List<InstalledAppInfo>,
        aliases: Map<String, String>
    ): ActionExecutionOutcome
}

interface AutomationLogSink {
    suspend fun record(log: AutomationLogEntity)
}

class RoomAutomationLogSink(private val dao: AutomationLogDao) : AutomationLogSink {
    override suspend fun record(log: AutomationLogEntity) {
        dao.insertLog(log)
    }
}

class AndroidActionExecutorGateway(
    private val deviceControl: DeviceControlManager,
    private val appManager: InstalledAppManager,
    private val accessibilityController: AccessibilityController,
    private val onOpenCameraRequested: () -> Unit,
    private val onAnalyzeScreenRequested: suspend (String) -> Pair<Boolean, String>,
    private val fusionEngine: ScreenContextFusionEngine = ScreenContextFusionEngine(),
    private val onVisualLocateElement: (suspend (String) -> ElementBounds?)? = null,
    private val onReadNotificationsRequested: (() -> String)? = null,
    private val onUnlockAndResumeRequested: ((String?) -> Pair<Boolean, String>)? = null
) : ActionExecutorGateway {

    private var lastPreActionContext: ScreenContext? = null

    override suspend fun executeAndVerify(
        action: PlannedAction,
        installedApps: List<InstalledAppInfo>,
        aliases: Map<String, String>
    ): ActionExecutionOutcome {
        val stepStartMs = System.currentTimeMillis()
        val outcome = when (action.type) {
            "open_app", "switch_app" -> handleOpenApp(action, installedApps, aliases)
            "close_or_exit_app" -> {
                val res = accessibilityController.navigateHome()
                ActionExecutionOutcome(res.first, res.first, if (res.first) "Exited active app to Home." else res.second)
            }
            "find_app", "search_installed_apps" -> {
                val query = action.target.ifBlank { action.value }
                val matches = appManager.searchInstalledApps(query, installedApps, aliases)
                if (matches.isNotEmpty()) {
                    val names = matches.take(6).joinToString(", ") { it.appName }
                    ActionExecutionOutcome(true, verified = true, note = "Found ${matches.size} app(s): $names.")
                } else {
                    ActionExecutionOutcome(false, verified = false, note = "No installed launchable apps matched \"$query\".")
                }
            }
            "search_web" -> {
                val q = action.target.ifBlank { action.value }
                val note = deviceControl.openWebSearch(q)
                val ok = !note.startsWith("Could not")
                ActionExecutionOutcome(ok, verified = ok, note = note)
            }
            "set_volume" -> {
                val digits = (action.value.ifBlank { action.target }).filter { it.isDigit() }
                val pct = digits.toIntOrNull()?.coerceIn(0, 100) ?: 50
                val note = deviceControl.setMediaVolumePercent(pct)
                val actual = deviceControl.refreshTelemetry().mediaVolumePercent
                val verified = abs(actual - pct) <= 12
                ActionExecutionOutcome(
                    success = verified,
                    verified = verified,
                    note = if (verified) "$note (verified at $actual%)" else "Volume request sent, current level is $actual%."
                )
            }
            "set_brightness" -> {
                val digits = (action.value.ifBlank { action.target }).filter { it.isDigit() }
                val pct = digits.toIntOrNull()?.coerceIn(5, 100) ?: 60
                val (ok, note) = deviceControl.setScreenBrightnessIfPermitted(pct)
                ActionExecutionOutcome(ok, verified = ok, note = note)
            }
            "toggle_flashlight" -> {
                val desired = when (action.value.lowercase(Locale.ROOT)) {
                    "on", "true", "enable" -> true
                    "off", "false", "disable" -> false
                    else -> null
                }
                val note = deviceControl.toggleFlashlight(desired)
                val ok = !note.startsWith("Unable") && !note.startsWith("No camera")
                ActionExecutionOutcome(ok, verified = ok, note = note)
            }
            "open_camera" -> {
                onOpenCameraRequested()
                ActionExecutionOutcome(true, verified = true, note = "Opened Humera Camera AI interface.")
            }
            "open_wifi_settings" -> {
                val ok = deviceControl.openWifiSettings()
                ActionExecutionOutcome(ok, ok, if (ok) "Opened Android Wi-Fi settings." else "Unable to open Wi-Fi settings.")
            }
            "open_bluetooth_settings" -> {
                val ok = deviceControl.openBluetoothSettings()
                ActionExecutionOutcome(ok, ok, if (ok) "Opened Android Bluetooth settings." else "Unable to open Bluetooth settings.")
            }
            "open_display_settings" -> {
                val ok = deviceControl.openDisplaySettings()
                ActionExecutionOutcome(ok, ok, if (ok) "Opened Display settings." else "Unable to open Display settings.")
            }
            "open_sound_settings" -> {
                val ok = deviceControl.openSoundSettings()
                ActionExecutionOutcome(ok, ok, if (ok) "Opened Sound settings." else "Unable to open Sound settings.")
            }
            "open_location_settings" -> {
                val ok = deviceControl.openLocationSettings()
                ActionExecutionOutcome(ok, ok, if (ok) "Opened Location settings." else "Unable to open Location settings.")
            }
            "open_app_settings" -> {
                val ok = deviceControl.openAllAppsSettings()
                ActionExecutionOutcome(ok, ok, if (ok) "Opened Application settings." else "Unable to open Application settings.")
            }
            "open_notification_settings" -> {
                val ok = deviceControl.openAppNotificationSettings()
                ActionExecutionOutcome(ok, ok, if (ok) "Opened Notification settings." else "Unable to open Notification settings.")
            }
            "navigate_to_settings" -> {
                val targetLow = action.target.lowercase(Locale.ROOT)
                val ok = when {
                    targetLow.contains("wifi") -> deviceControl.openWifiSettings()
                    targetLow.contains("bluetooth") -> deviceControl.openBluetoothSettings()
                    targetLow.contains("display") -> deviceControl.openDisplaySettings()
                    targetLow.contains("sound") -> deviceControl.openSoundSettings()
                    targetLow.contains("location") -> deviceControl.openLocationSettings()
                    targetLow.contains("accessibility") -> deviceControl.openAccessibilitySettings()
                    targetLow.contains("battery") -> deviceControl.openBatteryOptimizationSettings()
                    else -> deviceControl.openSettingsScreen(android.provider.Settings.ACTION_SETTINGS)
                }
                ActionExecutionOutcome(ok, ok, if (ok) "Opened Android ${action.target.ifBlank { "System" }} Settings." else "Unable to open Settings.")
            }
            "lock_screen" -> {
                val (ok, note) = deviceControl.lockDevice(accessibilityController)
                ActionExecutionOutcome(ok, ok, note)
            }
            "unlock_and_resume" -> {
                val callback = onUnlockAndResumeRequested
                if (callback != null) {
                    val (ok, note) = callback(action.value.ifBlank { action.target }.ifBlank { null })
                    ActionExecutionOutcome(ok, ok, note)
                } else {
                    ActionExecutionOutcome(false, false, "Unlock-and-resume handler is not attached.")
                }
            }
            "media_play_pause" -> {
                val note = deviceControl.controlMediaPlayback(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)
                val ok = !note.startsWith("Media control unavailable")
                ActionExecutionOutcome(ok, ok, note)
            }
            "media_next" -> {
                val note = deviceControl.controlMediaPlayback(KeyEvent.KEYCODE_MEDIA_NEXT)
                val ok = !note.startsWith("Media control unavailable")
                ActionExecutionOutcome(ok, ok, note)
            }
            "media_previous" -> {
                val note = deviceControl.controlMediaPlayback(KeyEvent.KEYCODE_MEDIA_PREVIOUS)
                val ok = !note.startsWith("Media control unavailable")
                ActionExecutionOutcome(ok, ok, note)
            }
            "check_battery" -> {
                val t = deviceControl.refreshTelemetry()
                val chargingLabel = if (t.isCharging) "charging" else "not charging"
                ActionExecutionOutcome(true, true, "Battery is at ${t.batteryLevel}% ($chargingLabel).")
            }
            "check_storage" -> {
                val t = deviceControl.refreshTelemetry()
                ActionExecutionOutcome(true, true, String.format(Locale.US, "%.1f GB free of %.1f GB.", t.availableStorageGb, t.totalStorageGb))
            }
            "check_time_date" -> {
                ActionExecutionOutcome(true, true, deviceControl.getCurrentTimeDateSummary())
            }
            "check_network" -> {
                ActionExecutionOutcome(true, true, deviceControl.getNetworkStatusSummary())
            }
            "read_notifications" -> {
                val summary = onReadNotificationsRequested?.invoke()
                    ?: "Notification access is not enabled. Enable Notification Access in Permission Hub."
                val ok = !summary.startsWith("Notification access is not enabled")
                ActionExecutionOutcome(ok, ok, summary)
            }
            "device_info" -> {
                ActionExecutionOutcome(true, true, deviceControl.getDeviceInfoSummary())
            }
            "scroll_down", "scroll_forward" -> accessibilityController.scrollDown().toOutcome()
            "scroll_up", "scroll_backward" -> accessibilityController.scrollUp().toOutcome()
            "swipe" -> {
                val dir = (action.value.ifBlank { action.target }).lowercase(Locale.ROOT)
                when {
                    dir.contains("left") -> accessibilityController.swipeLeft().toOutcome()
                    dir.contains("right") -> accessibilityController.swipeRight().toOutcome()
                    dir.contains("down") -> accessibilityController.swipeDown().toOutcome()
                    else -> accessibilityController.swipeUp().toOutcome()
                }
            }
            "swipe_left" -> accessibilityController.swipeLeft().toOutcome()
            "swipe_right" -> accessibilityController.swipeRight().toOutcome()
            "swipe_up" -> accessibilityController.swipeUp().toOutcome()
            "swipe_down" -> accessibilityController.swipeDown().toOutcome()
            "press_back", "back" -> accessibilityController.pressBack().toOutcome()
            "go_home", "home" -> accessibilityController.navigateHome().toOutcome()
            "open_recents", "recents" -> accessibilityController.openRecents().toOutcome()
            "open_notifications" -> accessibilityController.openNotifications().toOutcome()
            "open_quick_settings" -> accessibilityController.openQuickSettings().toOutcome()
            "click_element" -> handleClickWithDynamicRecovery(action)
            "send_chat_message" -> handleSendChatMessage(action)
            "long_press_element", "long_click_element" ->
                accessibilityController.longClickElementWithRetry(action.target).toOutcome()
            "type_text", "set_text" -> handleSetTextWithRecovery(action)
            "clear_text" -> accessibilityController.clearText(action.target).toOutcome()
            "copy_text" -> accessibilityController.copyText(action.target).toOutcome()
            "paste_text" -> accessibilityController.pasteText(action.target).toOutcome()
            "select_text" -> accessibilityController.selectText(action.target).toOutcome()
            "focus_element" -> handleFocusElement(action)
            "press_enter" -> accessibilityController.pressEnter().toOutcome()
            "wait_for_ui" -> {
                val timeout = action.value.toLongOrNull()?.coerceIn(500L, 10_000L) ?: 4000L
                val (ok, ctx) = accessibilityController.waitForForegroundOrUi(action.target, timeoutMs = timeout)
                if (ok) {
                    val label = ctx?.applicationName?.ifBlank { ctx.packageName } ?: action.target
                    ActionExecutionOutcome(true, true, "UI ready for $label.")
                } else {
                    ActionExecutionOutcome(
                        false,
                        false,
                        "Timed out waiting for \"${action.target}\" UI to appear. Verify Accessibility Service is active."
                    )
                }
            }
            "verify_action" -> {
                val after = accessibilityController.extractScreenContext()
                val verification = fusionEngine.verifyPostActionTransition(
                    actionType = if (action.target.equals("Send", true)) "send_chat_message" else "click_element",
                    target = action.target,
                    value = action.value,
                    before = lastPreActionContext,
                    after = after
                )
                ActionExecutionOutcome(verification.verified, verification.verified, verification.reason)
            }
            "inspect_screen_elements", "read_screen" -> {
                if (!accessibilityController.isConnected()) {
                    ActionExecutionOutcome(false, false, "Accessibility Service is disabled. Enable it to inspect visible screen elements.")
                } else {
                    val tree = accessibilityController.inspectCurrentScreen()
                    val ok = tree.isNotBlank() && !tree.startsWith("No active")
                    ActionExecutionOutcome(ok, ok, tree.take(360))
                }
            }
            "analyze_screen", "take_screenshot" -> {
                val (ok, note) = onAnalyzeScreenRequested(action.target.ifBlank { "Describe the current visible screen." })
                ActionExecutionOutcome(ok, ok, note)
            }
            "send_message_draft" -> {
                val note = deviceControl.openSmsDraft(action.target, action.value)
                val ok = !note.startsWith("Could not")
                ActionExecutionOutcome(ok, ok, note)
            }
            "make_call_confirm" -> {
                val note = deviceControl.openDialerWithNumber(action.target)
                val ok = !note.startsWith("Could not")
                ActionExecutionOutcome(ok, ok, note)
            }
            "ask_clarification" -> {
                val q = action.value.ifBlank { action.target.ifBlank { "Could you clarify which option you want?" } }
                ActionExecutionOutcome(true, true, q)
            }
            else -> ActionExecutionOutcome(false, false, "Unsupported action type: ${action.type}")
        }

        val elapsed = (System.currentTimeMillis() - stepStartMs).coerceAtLeast(1L)
        HumeraDiagnosticsLogger.log(
            type = DiagnosticEventType.AUTOMATION_ACTION_EXECUTED,
            message = "${action.type}(${action.target}) -> ${if (outcome.success) "OK" else "FAIL"}",
            metadata = mapOf(
                "verified" to outcome.verified.toString(),
                "elapsedMs" to elapsed.toString()
            )
        )
        return outcome
    }

    private suspend fun handleOpenApp(
        action: PlannedAction,
        installedApps: List<InstalledAppInfo>,
        aliases: Map<String, String>
    ): ActionExecutionOutcome {
        val resolution = appManager.resolveAppWithDiagnostics(action.target, installedApps, aliases)
        if (resolution.status == AppResolutionStatus.DISABLED) {
            return ActionExecutionOutcome(false, false, resolution.message)
        }
        val pkg = resolution.resolvedPackage
        if (resolution.status != AppResolutionStatus.FOUND_LAUNCHABLE || pkg.isNullOrBlank()) {
            return ActionExecutionOutcome(false, false, resolution.message)
        }
        if (!appManager.launchApp(pkg)) {
            return ActionExecutionOutcome(false, false, "Unable to launch ${resolution.appInfo?.appName ?: pkg}.")
        }
        val label = resolution.appInfo?.appName ?: resolution.profile?.canonicalName ?: pkg
        if (accessibilityController.isConnected()) {
            val (fgOk, _) = accessibilityController.waitForForegroundOrUi(pkg, timeoutMs = 3000L)
            if (fgOk) {
                return ActionExecutionOutcome(true, verified = true, note = "Launched and verified $label in foreground.")
            }
        }
        return ActionExecutionOutcome(true, verified = true, note = "Launched $label.")
    }

    private suspend fun handleFocusElement(action: PlannedAction): ActionExecutionOutcome {
        val activePkg = accessibilityController.getActivePackageName()
        val profile = AppCapabilityRegistry.findProfile(activePkg)
        val hints = buildList {
            if (action.target.isNotBlank()) add(action.target)
            profile?.inputFieldHints?.let { addAll(it) }
            addAll(listOf("Message", "Ask anything", "Search", "input"))
        }.distinct()

        for (hint in hints) {
            val (ok, note) = accessibilityController.focusElementWithRetry(hint)
            if (ok) return ActionExecutionOutcome(true, true, note)
        }
        return ActionExecutionOutcome(false, false, "Could not locate an input field to focus on the current screen.")
    }

    private suspend fun handleSetTextWithRecovery(action: PlannedAction): ActionExecutionOutcome {
        val textValue = action.value.ifBlank { action.target }
        val fieldHint = if (action.value.isNotBlank()) action.target else ""
        val before = accessibilityController.extractScreenContext()
        lastPreActionContext = before

        val (ok, note) = if (fieldHint.isNotBlank()) {
            accessibilityController.typeTextIntoFieldWithRetry(fieldHint, textValue)
        } else {
            accessibilityController.typeTextWithRetry(textValue)
        }
        if (ok) {
            return ActionExecutionOutcome(true, true, note)
        }

        // Dynamic UI Recovery: refresh context, try profile-specific input hints, then try visual locate
        HumeraDiagnosticsLogger.log(
            DiagnosticEventType.AUTOMATION_RECOVERY_ATTEMPT,
            "Recovering text input for hint=\"$fieldHint\""
        )
        val activePkg = accessibilityController.getActivePackageName()
        val profile = AppCapabilityRegistry.findProfile(activePkg)
        for (hint in profile?.inputFieldHints.orEmpty()) {
            val (rOk, rNote) = accessibilityController.typeTextIntoFieldWithRetry(hint, textValue)
            if (rOk) return ActionExecutionOutcome(true, true, "$rNote (recovered via $hint)")
        }

        val visualBox = onVisualLocateElement?.invoke(fieldHint.ifBlank { "Message input field" })
        if (visualBox != null && visualBox.isValid) {
            accessibilityController.tapBoundsCenter(visualBox, "input field")
            delay(300L)
            val (vOk, vNote) = accessibilityController.typeTextWithRetry(textValue)
            if (vOk) return ActionExecutionOutcome(true, true, "$vNote (recovered via visual input tap)")
        }
        return ActionExecutionOutcome(false, false, note)
    }

    private suspend fun handleClickWithDynamicRecovery(action: PlannedAction): ActionExecutionOutcome {
        val before = accessibilityController.extractScreenContext()
        lastPreActionContext = before

        // Step 1: Direct Accessibility click with retry
        val direct = accessibilityController.clickElementWithRetry(action.target)
        if (direct.first) {
            return ActionExecutionOutcome(true, true, direct.second)
        }

        // Step 2: Semantic synonym + App capability hint recovery
        val activePkg = before?.packageName?.ifBlank { accessibilityController.getActivePackageName() }.orEmpty()
        val profile = AppCapabilityRegistry.findProfile(activePkg)
        val expanded = buildList {
            addAll(fusionEngine.expandSynonyms(action.target))
            if (action.target.contains("send", true)) profile?.sendButtonHints?.let { addAll(it) }
            if (action.target.contains("search", true)) profile?.searchButtonHints?.let { addAll(it) }
        }.distinct()

        HumeraDiagnosticsLogger.log(
            DiagnosticEventType.AUTOMATION_RECOVERY_ATTEMPT,
            "Trying synonym & visual recovery for click(\"${action.target}\")"
        )
        val synRes = accessibilityController.clickBySynonymsWithRetry(expanded)
        if (synRes.first) {
            return ActionExecutionOutcome(true, true, "${synRes.second} (matched via synonym recovery)")
        }

        // Step 3: Layer C Fused Snapshot check (preserve fresh Layer B visual elements for the same active package)
        val refreshed = accessibilityController.extractScreenContext()
        val existingFresh = fusionEngine.getFreshSnapshot()
        val samePackageVisuals = if (existingFresh != null &&
            (refreshed == null || refreshed.packageName.isBlank() || existingFresh.packageName == refreshed.packageName)
        ) {
            existingFresh.visualElements
        } else {
            emptyList()
        }
        val freshSnapshot = fusionEngine.fuse(
            accessibilityContext = refreshed,
            visualAnalysis = if (samePackageVisuals.isNotEmpty()) existingFresh?.visualAnalysis else null,
            rawVisualElements = samePackageVisuals
        )
        val matched = fusionEngine.matchTargetElement(action.target, freshSnapshot)
        if (matched != null && matched.bounds.isValid) {
            val tapRes = accessibilityController.tapBoundsCenter(matched.bounds, matched.displayLabel)
            if (tapRes.first) {
                val srcLabel = if (matched.source == ElementMatchSource.VISUAL_COORDINATE) "visual coordinates" else "accessibility bounds"
                return ActionExecutionOutcome(true, true, "${tapRes.second} (recovered via $srcLabel)")
            }
        }

        // Step 4: On-demand Layer B visual localization fallback (only when Screen Vision is active & consented)
        val visualBox = onVisualLocateElement?.invoke(action.target)
        if (visualBox != null && visualBox.isValid) {
            val tapRes = accessibilityController.tapBoundsCenter(visualBox, action.target)
            if (tapRes.first) {
                return ActionExecutionOutcome(true, true, "Tapped \"${action.target}\" via Screen Vision visual coordinates.")
            }
        }

        return ActionExecutionOutcome(false, false, direct.second)
    }

    /**
     * Dedicated guarded chat-message send step with [DuplicateSubmissionGuard] so retries never
     * double-send the same prompt/message into ChatGPT, WhatsApp, or Telegram.
     */
    private suspend fun handleSendChatMessage(action: PlannedAction): ActionExecutionOutcome {
        val activePkg = accessibilityController.getActivePackageName().ifBlank { "active_app" }
        val payload = action.value.ifBlank { action.target }
        val fingerprint = fusionEngine.duplicateSubmissionGuard.buildFingerprint(activePkg, "send_chat_message", payload)
        if (fusionEngine.duplicateSubmissionGuard.isDuplicate(fingerprint)) {
            return ActionExecutionOutcome(
                success = true,
                verified = true,
                note = "Duplicate send prevented: this message was already submitted in $activePkg."
            )
        }

        val clickOutcome = handleClickWithDynamicRecovery(action.copy(type = "click_element", target = action.target.ifBlank { "Send" }))
        if (clickOutcome.success) {
            fusionEngine.duplicateSubmissionGuard.recordCommitted(fingerprint)
            return clickOutcome
        }

        // Fallback to IME Enter action if Send button wasn't directly clickable
        val enterRes = accessibilityController.pressEnter()
        if (enterRes.first) {
            fusionEngine.duplicateSubmissionGuard.recordCommitted(fingerprint)
            return ActionExecutionOutcome(true, true, "Submitted message via keyboard Enter action.")
        }
        return clickOutcome
    }

    private fun Pair<Boolean, String>.toOutcome(): ActionExecutionOutcome =
        ActionExecutionOutcome(success = first, verified = first, note = second)
}

class TaskOrchestrator(
    private val gateway: ActionExecutorGateway,
    private val logSink: AutomationLogSink,
    private val uiStepSettleDelayMs: Long = 450L,
    private val baseRetryBackoffMs: Long = 300L
) {
    constructor(
        deviceControl: DeviceControlManager,
        appManager: InstalledAppManager,
        accessibilityController: AccessibilityController,
        automationLogDao: AutomationLogDao,
        onOpenCameraRequested: () -> Unit,
        onAnalyzeScreenRequested: suspend (String) -> Pair<Boolean, String>,
        fusionEngine: ScreenContextFusionEngine = ScreenContextFusionEngine(),
        onVisualLocateElement: (suspend (String) -> ElementBounds?)? = null,
        onReadNotificationsRequested: (() -> String)? = null,
        onUnlockAndResumeRequested: ((String?) -> Pair<Boolean, String>)? = null
    ) : this(
        gateway = AndroidActionExecutorGateway(
            deviceControl = deviceControl,
            appManager = appManager,
            accessibilityController = accessibilityController,
            onOpenCameraRequested = onOpenCameraRequested,
            onAnalyzeScreenRequested = onAnalyzeScreenRequested,
            fusionEngine = fusionEngine,
            onVisualLocateElement = onVisualLocateElement,
            onReadNotificationsRequested = onReadNotificationsRequested,
            onUnlockAndResumeRequested = onUnlockAndResumeRequested
        ),
        logSink = RoomAutomationLogSink(automationLogDao)
    )

    companion object {
        val UI_DEPENDENT_TYPES: Set<String> = setOf(
            "open_app", "close_or_exit_app", "switch_app", "search_web", "open_camera",
            "open_wifi_settings", "open_bluetooth_settings", "open_display_settings",
            "open_sound_settings", "open_location_settings", "open_app_settings",
            "open_notification_settings", "navigate_to_settings", "lock_screen", "unlock_and_resume",
            "scroll_down", "scroll_up", "scroll_forward", "scroll_backward",
            "swipe", "swipe_left", "swipe_right", "swipe_up", "swipe_down",
            "press_back", "back", "go_home", "home", "open_recents", "recents",
            "open_notifications", "open_quick_settings",
            "click_element", "long_press_element", "long_click_element",
            "type_text", "set_text", "clear_text", "copy_text", "paste_text",
            "select_text", "focus_element", "press_enter", "send_chat_message",
            "inspect_screen_elements", "read_screen", "analyze_screen", "take_screenshot",
            "verify_action", "wait_for_ui",
            "send_message_draft", "make_call_confirm"
        )

        /**
         * Kahn's algorithm cycle detection. Returns IDs involved in dependency cycles (empty if DAG is valid).
         */
        fun detectDependencyCycleIds(actions: List<PlannedAction>): Set<String> {
            val idSet = actions.map { it.id }.toSet()
            val inDegree = mutableMapOf<String, Int>()
            val dependents = mutableMapOf<String, MutableList<String>>()
            for (action in actions) {
                val validDeps = action.dependsOn.filter { it in idSet }.distinct()
                inDegree[action.id] = validDeps.size
                for (dep in validDeps) {
                    dependents.getOrPut(dep) { mutableListOf() }.add(action.id)
                }
            }
            val queue = ArrayDeque(inDegree.filterValues { it == 0 }.keys)
            var visited = 0
            while (queue.isNotEmpty()) {
                val current = queue.removeFirst()
                visited++
                for (next in dependents[current].orEmpty()) {
                    val updated = (inDegree[next] ?: 0) - 1
                    inDegree[next] = updated
                    if (updated == 0) queue.addLast(next)
                }
            }
            return if (visited == actions.size) emptySet()
            else inDegree.filterValues { it > 0 }.keys
        }
    }

    private val _executionState = MutableStateFlow(TaskExecutionState())
    val executionState: StateFlow<TaskExecutionState> = _executionState.asStateFlow()

    private val runGeneration = AtomicLong(0L)
    private var activeJob: Job? = null
    private var confirmationDeferred: CompletableDeferred<Boolean>? = null

    fun confirmPendingSensitiveAction(approved: Boolean) {
        confirmationDeferred?.let { deferred ->
            if (!deferred.isCompleted) {
                deferred.complete(approved)
            }
        }
    }

    fun cancelExecution() {
        runGeneration.incrementAndGet()
        confirmationDeferred?.let { if (!it.isCompleted) it.complete(false) }
        confirmationDeferred = null
        activeJob?.cancel()
        activeJob = null
        _executionState.update { state ->
            if (state.actions.isEmpty()) state.copy(isRunning = false, pendingConfirmation = null)
            else state.copy(
                isRunning = false,
                pendingConfirmation = null,
                actions = state.actions.map { step ->
                    if (step.status == StepExecutionStatus.PENDING ||
                        step.status == StepExecutionStatus.RUNNING ||
                        step.status == StepExecutionStatus.WAITING_CONFIRMATION
                    ) {
                        step.copy(status = StepExecutionStatus.CANCELLED, resultNote = "Cancelled by user")
                    } else step
                },
                summaryMessage = "Execution cancelled.",
                lastActionResultNote = "Execution cancelled by user."
            )
        }
    }

    fun executePlan(
        scope: CoroutineScope,
        plan: TaskPlan,
        prompt: String,
        settings: HumeraSettings,
        installedApps: List<InstalledAppInfo>,
        aliases: Map<String, String>,
        initialMetrics: AutomationLatencyMetrics? = null,
        onFinished: (String) -> Unit
    ): Job {
        cancelExecution()
        val myGeneration = runGeneration.incrementAndGet()
        val taskStartMs = System.currentTimeMillis()
        val cappedActions = plan.actions.take(settings.maxTaskCount.coerceIn(1, 10))

        // Validate DAG cycles upfront so cyclic plans fail cleanly instead of hanging
        val cycleIds = detectDependencyCycleIds(cappedActions)
        if (cycleIds.isNotEmpty()) {
            val failedActions = cappedActions.map { step ->
                if (step.id in cycleIds) {
                    step.copy(status = StepExecutionStatus.FAILED, resultNote = "Dependency cycle detected")
                } else {
                    step.copy(status = StepExecutionStatus.CANCELLED, resultNote = "Aborted due to cycle in plan")
                }
            }
            val msg = "Execution aborted: dependency cycle detected in ${cycleIds.joinToString(", ")}."
            _executionState.value = TaskExecutionState(
                taskId = plan.taskId,
                prompt = prompt,
                actions = failedActions,
                isRunning = false,
                summaryMessage = msg,
                currentVoiceCommand = prompt,
                lastActionResultNote = msg,
                latencyMetrics = initialMetrics
            )
            return scope.launch {
                logSink.record(
                    AutomationLogEntity(
                        taskId = plan.taskId,
                        prompt = prompt,
                        totalSteps = cappedActions.size,
                        completedSteps = 0,
                        failedSteps = cycleIds.size,
                        status = "FAILED",
                        details = msg
                    )
                )
                onFinished(msg)
            }
        }

        val validIdSet = cappedActions.map { it.id }.toSet()
        val sanitizedActions = cappedActions.map { step ->
            step.copy(dependsOn = step.dependsOn.filter { it in validIdSet }.distinct())
        }

        _executionState.value = TaskExecutionState(
            taskId = plan.taskId,
            prompt = prompt,
            actions = sanitizedActions,
            isRunning = true,
            summaryMessage = "${sanitizedActions.size} task(s) queued...",
            currentVoiceCommand = prompt,
            lastActionResultNote = "Starting ${sanitizedActions.size} step(s)...",
            latencyMetrics = initialMetrics
        )

        val job = scope.launch {
            val completedIds = mutableSetOf<String>()
            val failedOrCancelledIds = mutableSetOf<String>()
            val remaining = sanitizedActions.map { it.id }.toMutableList()
            val semaphore = Semaphore(settings.maxConcurrentApiRequests.coerceIn(1, 4))
            var totalActionExecMs = 0L

            try {
                while (remaining.isNotEmpty()) {
                    val currentActions = _executionState.value.actions

                    // Mark steps whose prerequisites already failed/cancelled immediately
                    val blockedByFailure = remaining.mapNotNull { id ->
                        currentActions.firstOrNull { it.id == id }
                    }.filter { action ->
                        action.dependsOn.any { dep -> dep in failedOrCancelledIds }
                    }
                    if (blockedByFailure.isNotEmpty()) {
                        for (blocked in blockedByFailure) {
                            updateStep(
                                myGeneration,
                                blocked.id,
                                StepExecutionStatus.FAILED,
                                "Skipped because prerequisite step failed or was declined"
                            )
                            failedOrCancelledIds.add(blocked.id)
                            remaining.remove(blocked.id)
                        }
                        continue
                    }

                    val readyBatch = remaining.mapNotNull { id ->
                        currentActions.firstOrNull { it.id == id }
                    }.filter { action ->
                        action.dependsOn.all { dep -> dep in completedIds }
                    }

                    if (readyBatch.isEmpty()) {
                        remaining.forEach { stuckId ->
                            updateStep(myGeneration, stuckId, StepExecutionStatus.FAILED, "Unresolvable dependency")
                            failedOrCancelledIds.add(stuckId)
                        }
                        remaining.clear()
                        break
                    }

                    val nonUiReady = readyBatch.filter { it.type !in UI_DEPENDENT_TYPES }
                    val uiReady = readyBatch.filter { it.type in UI_DEPENDENT_TYPES }

                    // Bounded parallel execution for genuinely independent non-UI tasks
                    if (nonUiReady.isNotEmpty()) {
                        val batchStart = System.currentTimeMillis()
                        val results = coroutineScope {
                            nonUiReady.map { action ->
                                async {
                                    semaphore.withPermit {
                                        action.id to runSingleActionWithPolicy(
                                            myGeneration, action, settings, installedApps, aliases
                                        )
                                    }
                                }
                            }.awaitAll()
                        }
                        totalActionExecMs += (System.currentTimeMillis() - batchStart).coerceAtLeast(1L)
                        for ((id, ok) in results) {
                            if (ok) completedIds.add(id) else failedOrCancelledIds.add(id)
                            remaining.remove(id)
                        }
                    }

                    // Strict sequential execution for UI-dependent screen actions
                    for (uiAction in uiReady) {
                        val uiStart = System.currentTimeMillis()
                        val ok = runSingleActionWithPolicy(
                            myGeneration, uiAction, settings, installedApps, aliases
                        )
                        totalActionExecMs += (System.currentTimeMillis() - uiStart).coerceAtLeast(1L)
                        if (ok) completedIds.add(uiAction.id) else failedOrCancelledIds.add(uiAction.id)
                        remaining.remove(uiAction.id)
                        if (remaining.isNotEmpty() && uiStepSettleDelayMs > 0L) {
                            delay(uiStepSettleDelayMs)
                        }
                    }
                }

                if (runGeneration.get() != myGeneration) return@launch

                val totalMs = (System.currentTimeMillis() - taskStartMs).coerceAtLeast(1L)
                val finalMetrics = (initialMetrics ?: AutomationLatencyMetrics()).copy(
                    actionExecutionMs = totalActionExecMs,
                    totalTaskCompletionMs = totalMs,
                    recordedAtMs = System.currentTimeMillis()
                )
                HumeraDiagnosticsLogger.log(
                    type = DiagnosticEventType.LATENCY_METRIC,
                    message = "Task completed in ${totalMs}ms",
                    metadata = mapOf(
                        "actionExecMs" to totalActionExecMs.toString(),
                        "steps" to sanitizedActions.size.toString()
                    )
                )

                val finalState = _executionState.value
                val summary = buildString {
                    append("Completed ${finalState.completedCount}/${finalState.totalCount} tasks.")
                    if (finalState.failedCount > 0) {
                        append(" ${finalState.failedCount} failed.")
                    }
                    val cancelledCount = finalState.actions.count { it.status == StepExecutionStatus.CANCELLED }
                    if (cancelledCount > 0) {
                        append(" $cancelledCount declined/cancelled.")
                    }
                }
                _executionState.update {
                    it.copy(
                        isRunning = false,
                        pendingConfirmation = null,
                        summaryMessage = summary,
                        latencyMetrics = finalMetrics
                    )
                }

                val statusLabel = when {
                    finalState.completedCount == finalState.totalCount -> "COMPLETED"
                    finalState.completedCount > 0 -> "PARTIAL"
                    else -> "FAILED"
                }
                val details = finalState.actions.joinToString("\n") {
                    "[${it.status}] ${it.label}: ${it.resultNote}"
                }
                logSink.record(
                    AutomationLogEntity(
                        taskId = plan.taskId,
                        prompt = prompt,
                        totalSteps = finalState.totalCount,
                        completedSteps = finalState.completedCount,
                        failedSteps = finalState.failedCount,
                        status = statusLabel,
                        details = details
                    )
                )
                onFinished(summary)
            } catch (e: CancellationException) {
                logSink.record(
                    AutomationLogEntity(
                        taskId = plan.taskId,
                        prompt = prompt,
                        totalSteps = sanitizedActions.size,
                        completedSteps = completedIds.size,
                        failedSteps = failedOrCancelledIds.size,
                        status = "CANCELLED",
                        details = "Task execution cancelled."
                    )
                )
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Orchestrator error", e)
                val msg = e.localizedMessage ?: "Automation error."
                if (runGeneration.get() == myGeneration) {
                    _executionState.update {
                        it.copy(
                            isRunning = false,
                            pendingConfirmation = null,
                            summaryMessage = msg,
                            lastActionResultNote = msg
                        )
                    }
                }
                onFinished(msg)
            }
        }
        activeJob = job
        return job
    }

    private suspend fun runSingleActionWithPolicy(
        generation: Long,
        action: PlannedAction,
        settings: HumeraSettings,
        installedApps: List<InstalledAppInfo>,
        aliases: Map<String, String>
    ): Boolean {
        val isSensitive = action.risk == ActionRisk.HIGH ||
            action.type == "send_message_draft" ||
            action.type == "make_call_confirm"

        if (isSensitive && settings.confirmSensitiveActions) {
            updateStep(generation, action.id, StepExecutionStatus.WAITING_CONFIRMATION, "Waiting for explicit confirmation")
            val deferred = CompletableDeferred<Boolean>()
            confirmationDeferred = deferred
            if (runGeneration.get() == generation) {
                _executionState.update { it.copy(pendingConfirmation = action) }
            }
            val approved = try {
                deferred.await()
            } finally {
                if (confirmationDeferred === deferred) confirmationDeferred = null
                if (runGeneration.get() == generation) {
                    _executionState.update { it.copy(pendingConfirmation = null) }
                }
            }
            if (!approved) {
                updateStep(generation, action.id, StepExecutionStatus.CANCELLED, "Declined by user")
                return false
            }
        }

        val maxAttempts = (settings.retryCount.coerceIn(0, 3)) + 1
        val timeoutMs = settings.actionTimeoutSeconds.coerceIn(1, 60) * 1000L

        for (attempt in 1..maxAttempts) {
            updateStep(
                generation,
                action.id,
                StepExecutionStatus.RUNNING,
                if (attempt == 1) "Executing..." else "Retrying ($attempt/$maxAttempts)..."
            )
            try {
                val outcome = withTimeout(timeoutMs) {
                    gateway.executeAndVerify(action, installedApps, aliases)
                }
                if (outcome.success && outcome.verified) {
                    updateStep(generation, action.id, StepExecutionStatus.COMPLETED, outcome.note)
                    return true
                }
                if (attempt == maxAttempts) {
                    val failureNote = if (outcome.success && !outcome.verified) {
                        "Unverified action result: ${outcome.note}"
                    } else {
                        outcome.note
                    }
                    updateStep(generation, action.id, StepExecutionStatus.FAILED, failureNote)
                    return false
                }
                val backoffMs = (baseRetryBackoffMs * (1 shl (attempt - 1))).coerceAtMost(2500L)
                if (backoffMs > 0L) delay(backoffMs)
            } catch (e: TimeoutCancellationException) {
                currentCoroutineContext().ensureActive()
                val errMsg = "Step timed out after ${settings.actionTimeoutSeconds.coerceIn(1, 60)}s."
                if (attempt == maxAttempts) {
                    updateStep(generation, action.id, StepExecutionStatus.FAILED, errMsg)
                    return false
                }
                val backoffMs = (baseRetryBackoffMs * (1 shl (attempt - 1))).coerceAtMost(2500L)
                if (backoffMs > 0L) delay(backoffMs)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val errMsg = e.localizedMessage ?: "Step failed."
                if (attempt == maxAttempts) {
                    updateStep(generation, action.id, StepExecutionStatus.FAILED, errMsg)
                    return false
                }
                val backoffMs = (baseRetryBackoffMs * (1 shl (attempt - 1))).coerceAtMost(2500L)
                if (backoffMs > 0L) delay(backoffMs)
            }
        }
        return false
    }

    private fun updateStep(generation: Long, id: String, status: StepExecutionStatus, note: String) {
        if (runGeneration.get() != generation) return
        _executionState.update { state ->
            state.copy(
                actions = state.actions.map { step ->
                    if (step.id == id) {
                        step.copy(
                            status = status,
                            verified = status == StepExecutionStatus.COMPLETED,
                            resultNote = note,
                            errorMessage = if (status == StepExecutionStatus.FAILED) note else ""
                        )
                    } else step
                },
                lastActionResultNote = note
            )
        }
    }
}

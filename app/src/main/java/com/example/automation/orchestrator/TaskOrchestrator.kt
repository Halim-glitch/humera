package com.example.automation.orchestrator

import android.util.Log
import android.view.KeyEvent
import com.example.accessibility.controller.AccessibilityController
import com.example.core.database.AutomationLogDao
import com.example.core.database.AutomationLogEntity
import com.example.device.DeviceControlManager
import com.example.device.InstalledAppManager
import com.example.domain.models.ActionRisk
import com.example.domain.models.HumeraSettings
import com.example.domain.models.InstalledAppInfo
import com.example.domain.models.PlannedAction
import com.example.domain.models.StepExecutionStatus
import com.example.domain.models.TaskExecutionState
import com.example.domain.models.TaskPlan
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeout

private const val TAG = "TaskOrchestrator"

class TaskOrchestrator(
    private val deviceControl: DeviceControlManager,
    private val appManager: InstalledAppManager,
    private val accessibilityController: AccessibilityController,
    private val automationLogDao: AutomationLogDao,
    private val onOpenCameraRequested: () -> Unit,
    private val onAnalyzeScreenRequested: suspend (String) -> String
) {
    private val _executionState = MutableStateFlow(TaskExecutionState())
    val executionState: StateFlow<TaskExecutionState> = _executionState.asStateFlow()

    private var activeJob: Job? = null
    private var confirmationDeferred: CompletableDeferred<Boolean>? = null

    private val uiDependentTypes = setOf(
        "open_app", "search_web", "open_camera", "open_wifi_settings",
        "open_bluetooth_settings", "open_display_settings", "open_sound_settings",
        "open_location_settings", "scroll_down", "scroll_up", "press_back",
        "go_home", "open_notifications", "open_quick_settings", "click_element",
        "type_text", "analyze_screen", "send_message_draft", "make_call_confirm"
    )

    fun confirmPendingSensitiveAction(approved: Boolean) {
        confirmationDeferred?.complete(approved)
    }

    fun cancelExecution() {
        confirmationDeferred?.complete(false)
        activeJob?.cancel()
        activeJob = null
        _executionState.update { state ->
            state.copy(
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
                summaryMessage = "Execution cancelled."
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
        onFinished: (String) -> Unit
    ) {
        cancelExecution()
        val cappedActions = plan.actions.take(settings.maxTaskCount.coerceIn(1, 10))
        _executionState.value = TaskExecutionState(
            taskId = plan.taskId,
            prompt = prompt,
            actions = cappedActions,
            isRunning = true,
            summaryMessage = "${cappedActions.size} task(s) queued..."
        )

        activeJob = scope.launch {
            val completedIds = mutableSetOf<String>()
            val failedIds = mutableSetOf<String>()
            val remaining = cappedActions.map { it.id }.toMutableList()
            val semaphore = Semaphore(settings.maxConcurrentApiRequests.coerceIn(1, 4))

            try {
                while (remaining.isNotEmpty()) {
                    val currentActions = _executionState.value.actions
                    val readyBatch = remaining.mapNotNull { id ->
                        currentActions.firstOrNull { it.id == id }
                    }.filter { action ->
                        action.dependsOn.all { dep -> dep in completedIds }
                    }

                    if (readyBatch.isEmpty()) {
                        // Fail remaining steps whose dependencies failed or formed a cycle
                        remaining.forEach { blockedId ->
                            updateStep(blockedId, StepExecutionStatus.FAILED, "Skipped because prerequisite step failed")
                            failedIds.add(blockedId)
                        }
                        remaining.clear()
                        break
                    }

                    // UI-dependent actions execute strictly sequentially; independent telemetry/system checks can run in parallel
                    val nonUiReady = readyBatch.filter { it.type !in uiDependentTypes }
                    val uiReady = readyBatch.filter { it.type in uiDependentTypes }

                    if (nonUiReady.isNotEmpty()) {
                        coroutineScope {
                            nonUiReady.map { action ->
                                async {
                                    semaphore.withPermit {
                                        val ok = runSingleActionWithPolicy(action, settings, installedApps, aliases)
                                        if (ok) completedIds.add(action.id) else failedIds.add(action.id)
                                    }
                                }
                            }.awaitAll()
                        }
                        remaining.removeAll(nonUiReady.map { it.id }.toSet())
                    }

                    for (uiAction in uiReady) {
                        val ok = runSingleActionWithPolicy(uiAction, settings, installedApps, aliases)
                        if (ok) completedIds.add(uiAction.id) else failedIds.add(uiAction.id)
                        remaining.remove(uiAction.id)
                        if (remaining.isNotEmpty()) {
                            delay(450L) // Brief UI settle delay between sequential screen actions
                        }
                    }
                }

                val finalState = _executionState.value
                val summary = buildString {
                    append("Completed ${finalState.completedCount}/${finalState.totalCount} tasks.")
                    if (finalState.failedCount > 0) {
                        append(" ${finalState.failedCount} need attention.")
                    }
                }
                _executionState.update { it.copy(isRunning = false, summaryMessage = summary) }

                val statusLabel = when {
                    finalState.failedCount == 0 -> "COMPLETED"
                    finalState.completedCount > 0 -> "PARTIAL"
                    else -> "FAILED"
                }
                val details = finalState.actions.joinToString("\n") {
                    "[${it.status}] ${it.label}: ${it.resultNote}"
                }
                automationLogDao.insertLog(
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
                automationLogDao.insertLog(
                    AutomationLogEntity(
                        taskId = plan.taskId,
                        prompt = prompt,
                        totalSteps = cappedActions.size,
                        completedSteps = completedIds.size,
                        failedSteps = failedIds.size,
                        status = "CANCELLED",
                        details = "Task execution cancelled."
                    )
                )
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Orchestrator error", e)
                val msg = e.localizedMessage ?: "Automation error."
                _executionState.update { it.copy(isRunning = false, summaryMessage = msg) }
                onFinished(msg)
            }
        }
    }

    private suspend fun runSingleActionWithPolicy(
        action: PlannedAction,
        settings: HumeraSettings,
        installedApps: List<InstalledAppInfo>,
        aliases: Map<String, String>
    ): Boolean {
        val isSensitive = action.risk == ActionRisk.HIGH ||
            action.type == "send_message_draft" ||
            action.type == "make_call_confirm"

        if (isSensitive && settings.confirmSensitiveActions) {
            updateStep(action.id, StepExecutionStatus.WAITING_CONFIRMATION, "Waiting for user confirmation")
            val deferred = CompletableDeferred<Boolean>()
            confirmationDeferred = deferred
            _executionState.update { it.copy(pendingConfirmation = action) }
            val approved = deferred.await()
            _executionState.update { it.copy(pendingConfirmation = null) }
            if (!approved) {
                updateStep(action.id, StepExecutionStatus.CANCELLED, "Declined by user")
                return false
            }
        }

        val maxAttempts = (settings.retryCount.coerceIn(0, 3)) + 1
        val timeoutMs = settings.actionTimeoutSeconds.coerceIn(5, 60) * 1000L

        for (attempt in 1..maxAttempts) {
            updateStep(action.id, StepExecutionStatus.RUNNING, if (attempt == 1) "Executing..." else "Retrying ($attempt/$maxAttempts)...")
            try {
                val (success, note) = withTimeout(timeoutMs) {
                    executeNativeAction(action, installedApps, aliases)
                }
                if (success) {
                    updateStep(action.id, StepExecutionStatus.COMPLETED, note)
                    return true
                }
                if (attempt == maxAttempts) {
                    updateStep(action.id, StepExecutionStatus.FAILED, note)
                    return false
                }
                delay(350L)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val errMsg = e.localizedMessage ?: "Step timed out or failed."
                if (attempt == maxAttempts) {
                    updateStep(action.id, StepExecutionStatus.FAILED, errMsg)
                    return false
                }
                delay(350L)
            }
        }
        return false
    }

    private suspend fun executeNativeAction(
        action: PlannedAction,
        installedApps: List<InstalledAppInfo>,
        aliases: Map<String, String>
    ): Pair<Boolean, String> {
        return when (action.type) {
            "open_app" -> {
                val match = appManager.findPackageByNameOrAlias(action.target, installedApps, aliases)
                if (match != null && appManager.launchApp(match.packageName)) {
                    true to "Launched ${match.appName}."
                } else if (action.target.contains('.') && appManager.launchApp(action.target)) {
                    true to "Launched ${action.target}."
                } else {
                    false to "App \"${action.target}\" not found among installed launchable apps."
                }
            }
            "search_web" -> {
                val q = action.target.ifBlank { action.value }
                true to deviceControl.openWebSearch(q)
            }
            "set_volume" -> {
                val digits = (action.value.ifBlank { action.target }).filter { it.isDigit() }
                val pct = digits.toIntOrNull() ?: 50
                true to deviceControl.setMediaVolumePercent(pct)
            }
            "toggle_flashlight" -> {
                val desired = when (action.value.lowercase()) {
                    "on", "true", "enable" -> true
                    "off", "false", "disable" -> false
                    else -> null
                }
                val note = deviceControl.toggleFlashlight(desired)
                (!note.startsWith("Unable") && !note.startsWith("No camera")) to note
            }
            "open_camera" -> {
                onOpenCameraRequested()
                true to "Opened Humera Camera AI interface."
            }
            "open_wifi_settings" -> deviceControl.openWifiSettings() to "Opened Android Wi-Fi settings."
            "open_bluetooth_settings" -> deviceControl.openBluetoothSettings() to "Opened Android Bluetooth settings."
            "open_display_settings" -> deviceControl.openDisplaySettings() to "Opened Display settings."
            "open_sound_settings" -> deviceControl.openSoundSettings() to "Opened Sound settings."
            "open_location_settings" -> deviceControl.openLocationSettings() to "Opened Location settings."
            "media_play_pause" -> true to deviceControl.controlMediaPlayback(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)
            "media_next" -> true to deviceControl.controlMediaPlayback(KeyEvent.KEYCODE_MEDIA_NEXT)
            "check_battery" -> {
                val t = deviceControl.refreshTelemetry()
                val chargingLabel = if (t.isCharging) "charging" else "not charging"
                true to "Battery is at ${t.batteryLevel}% ($chargingLabel)."
            }
            "check_storage" -> {
                val t = deviceControl.refreshTelemetry()
                true to String.format("%.1f GB free of %.1f GB.", t.availableStorageGb, t.totalStorageGb)
            }
            "scroll_down" -> accessibilityController.scrollDown()
            "scroll_up" -> accessibilityController.scrollUp()
            "press_back" -> accessibilityController.pressBack()
            "go_home" -> accessibilityController.navigateHome()
            "open_notifications" -> accessibilityController.openNotifications()
            "open_quick_settings" -> accessibilityController.openQuickSettings()
            "click_element" -> accessibilityController.clickElement(action.target)
            "type_text" -> accessibilityController.typeText(action.value.ifBlank { action.target })
            "analyze_screen" -> {
                val note = onAnalyzeScreenRequested(action.target.ifBlank { "Describe the current visible screen." })
                (!note.startsWith("Screen capture")) to note
            }
            "send_message_draft" -> {
                true to deviceControl.openSmsDraft(action.target, action.value)
            }
            "make_call_confirm" -> {
                true to deviceControl.openDialerWithNumber(action.target)
            }
            else -> false to "Unsupported action type: ${action.type}"
        }
    }

    private fun updateStep(id: String, status: StepExecutionStatus, note: String) {
        _executionState.update { state ->
            state.copy(
                actions = state.actions.map { step ->
                    if (step.id == id) step.copy(status = status, resultNote = note) else step
                }
            )
        }
    }
}

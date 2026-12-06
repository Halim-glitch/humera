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
    private val onAnalyzeScreenRequested: suspend (String) -> Pair<Boolean, String>
) : ActionExecutorGateway {

    override suspend fun executeAndVerify(
        action: PlannedAction,
        installedApps: List<InstalledAppInfo>,
        aliases: Map<String, String>
    ): ActionExecutionOutcome {
        return when (action.type) {
            "open_app" -> {
                val match = appManager.findPackageByNameOrAlias(action.target, installedApps, aliases)
                val targetPkg = match?.packageName ?: action.target.takeIf { it.contains('.') }
                if (targetPkg != null && appManager.launchApp(targetPkg)) {
                    val label = match?.appName ?: targetPkg
                    ActionExecutionOutcome(true, verified = true, note = "Launched $label.")
                } else {
                    ActionExecutionOutcome(false, verified = false, note = "App \"${action.target}\" not found among installed launchable apps.")
                }
            }
            "search_installed_apps" -> {
                val matches = appManager.searchInstalledApps(action.target.ifBlank { action.value }, installedApps, aliases)
                if (matches.isNotEmpty()) {
                    val names = matches.take(6).joinToString(", ") { it.appName }
                    ActionExecutionOutcome(true, verified = true, note = "Found ${matches.size} app(s): $names.")
                } else {
                    ActionExecutionOutcome(false, verified = false, note = "No installed launchable apps matched \"${action.target}\".")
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
                val desired = when (action.value.lowercase()) {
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
                ActionExecutionOutcome(true, true, String.format("%.1f GB free of %.1f GB.", t.availableStorageGb, t.totalStorageGb))
            }
            "device_info" -> {
                ActionExecutionOutcome(true, true, deviceControl.getDeviceInfoSummary())
            }
            "scroll_down" -> accessibilityController.scrollDown().toOutcome()
            "scroll_up" -> accessibilityController.scrollUp().toOutcome()
            "swipe_left" -> accessibilityController.swipeLeft().toOutcome()
            "swipe_right" -> accessibilityController.swipeRight().toOutcome()
            "swipe_up" -> accessibilityController.swipeUp().toOutcome()
            "swipe_down" -> accessibilityController.swipeDown().toOutcome()
            "press_back" -> accessibilityController.pressBack().toOutcome()
            "go_home" -> accessibilityController.navigateHome().toOutcome()
            "open_recents" -> accessibilityController.openRecents().toOutcome()
            "open_notifications" -> accessibilityController.openNotifications().toOutcome()
            "open_quick_settings" -> accessibilityController.openQuickSettings().toOutcome()
            "click_element" -> accessibilityController.clickElementWithRetry(action.target).toOutcome()
            "long_press_element" -> accessibilityController.longClickElementWithRetry(action.target).toOutcome()
            "type_text" -> accessibilityController.typeTextWithRetry(action.value.ifBlank { action.target }).toOutcome()
            "inspect_screen_elements" -> {
                if (!accessibilityController.isConnected()) {
                    ActionExecutionOutcome(false, false, "Accessibility Service is disabled. Enable it to inspect visible screen elements.")
                } else {
                    val tree = accessibilityController.inspectCurrentScreen()
                    val ok = tree.isNotBlank() && !tree.startsWith("No active")
                    ActionExecutionOutcome(ok, ok, tree.take(260))
                }
            }
            "analyze_screen" -> {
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
        onAnalyzeScreenRequested: suspend (String) -> Pair<Boolean, String>
    ) : this(
        gateway = AndroidActionExecutorGateway(
            deviceControl = deviceControl,
            appManager = appManager,
            accessibilityController = accessibilityController,
            onOpenCameraRequested = onOpenCameraRequested,
            onAnalyzeScreenRequested = onAnalyzeScreenRequested
        ),
        logSink = RoomAutomationLogSink(automationLogDao)
    )

    companion object {
        val UI_DEPENDENT_TYPES: Set<String> = setOf(
            "open_app", "search_web", "open_camera", "open_wifi_settings",
            "open_bluetooth_settings", "open_display_settings", "open_sound_settings",
            "open_location_settings", "open_app_settings", "open_notification_settings",
            "scroll_down", "scroll_up", "swipe_left", "swipe_right", "swipe_up", "swipe_down",
            "press_back", "go_home", "open_recents", "open_notifications", "open_quick_settings",
            "click_element", "long_press_element", "type_text", "inspect_screen_elements",
            "analyze_screen", "send_message_draft", "make_call_confirm"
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
    ): Job {
        cancelExecution()
        val myGeneration = runGeneration.incrementAndGet()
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
                summaryMessage = msg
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
            summaryMessage = "${sanitizedActions.size} task(s) queued..."
        )

        val job = scope.launch {
            val completedIds = mutableSetOf<String>()
            val failedOrCancelledIds = mutableSetOf<String>()
            val remaining = sanitizedActions.map { it.id }.toMutableList()
            val semaphore = Semaphore(settings.maxConcurrentApiRequests.coerceIn(1, 4))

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
                        for ((id, ok) in results) {
                            if (ok) completedIds.add(id) else failedOrCancelledIds.add(id)
                            remaining.remove(id)
                        }
                    }

                    // Strict sequential execution for UI-dependent screen actions
                    for (uiAction in uiReady) {
                        val ok = runSingleActionWithPolicy(
                            myGeneration, uiAction, settings, installedApps, aliases
                        )
                        if (ok) completedIds.add(uiAction.id) else failedOrCancelledIds.add(uiAction.id)
                        remaining.remove(uiAction.id)
                        if (remaining.isNotEmpty() && uiStepSettleDelayMs > 0L) {
                            delay(uiStepSettleDelayMs)
                        }
                    }
                }

                if (runGeneration.get() != myGeneration) return@launch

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
                _executionState.update { it.copy(isRunning = false, pendingConfirmation = null, summaryMessage = summary) }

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
                    _executionState.update { it.copy(isRunning = false, pendingConfirmation = null, summaryMessage = msg) }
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
            } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
                kotlinx.coroutines.currentCoroutineContext().ensureActive()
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
                }
            )
        }
    }
}

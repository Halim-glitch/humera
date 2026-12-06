package com.example

import com.example.automation.orchestrator.ActionExecutionOutcome
import com.example.automation.orchestrator.ActionExecutorGateway
import com.example.automation.orchestrator.AutomationLogSink
import com.example.automation.orchestrator.TaskOrchestrator
import com.example.core.database.AutomationLogEntity
import com.example.domain.models.ActionRisk
import com.example.domain.models.HumeraSettings
import com.example.domain.models.InstalledAppInfo
import com.example.domain.models.PlannedAction
import com.example.domain.models.StepExecutionStatus
import com.example.domain.models.TaskPlan
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class TaskOrchestratorAuditTest {

    private class RecordingLogSink : AutomationLogSink {
        val logs = Collections.synchronizedList(mutableListOf<AutomationLogEntity>())
        override suspend fun record(log: AutomationLogEntity) {
            logs.add(log)
        }
    }

    @Test
    fun executesUpTo10CommandsRespectingDagOrderAndBoundedParallelism() = runTest {
        val executionOrder = Collections.synchronizedList(mutableListOf<String>())
        val activeParallel = AtomicInteger(0)
        val maxParallelObserved = AtomicInteger(0)

        val gateway = object : ActionExecutorGateway {
            override suspend fun executeAndVerify(
                action: PlannedAction,
                installedApps: List<InstalledAppInfo>,
                aliases: Map<String, String>
            ): ActionExecutionOutcome {
                val now = activeParallel.incrementAndGet()
                maxParallelObserved.accumulateAndGet(now, ::maxOf)
                delay(20L)
                executionOrder.add(action.id)
                activeParallel.decrementAndGet()
                return ActionExecutionOutcome(true, verified = true, note = "Verified ${action.id}")
            }
        }
        val logs = RecordingLogSink()
        val orchestrator = TaskOrchestrator(gateway, logs, uiStepSettleDelayMs = 0L, baseRetryBackoffMs = 10L)

        val actions = listOf(
            PlannedAction("a1", "check_battery", ""),
            PlannedAction("a2", "check_storage", ""),
            PlannedAction("a3", "set_volume", "", value = "40"),
            PlannedAction("a4", "open_app", "YouTube", dependsOn = listOf("a1", "a2")),
            PlannedAction("a5", "scroll_down", "", dependsOn = listOf("a4")),
            PlannedAction("a6", "scroll_up", "", dependsOn = listOf("a5")),
            PlannedAction("a7", "swipe_left", "", dependsOn = listOf("a6")),
            PlannedAction("a8", "swipe_right", "", dependsOn = listOf("a7")),
            PlannedAction("a9", "press_back", "", dependsOn = listOf("a8")),
            PlannedAction("a10", "go_home", "", dependsOn = listOf("a9"))
        )
        val plan = TaskPlan("task_dag", "multi_action", "10 step chain", actions)
        var summary = ""
        val job = orchestrator.executePlan(
            scope = this,
            plan = plan,
            prompt = "Run 10 commands",
            settings = HumeraSettings(maxConcurrentApiRequests = 2, maxTaskCount = 10, retryCount = 0),
            installedApps = emptyList(),
            aliases = emptyMap()
        ) { summary = it }
        job.join()

        assertEquals(10, orchestrator.executionState.value.completedCount)
        assertEquals(0, orchestrator.executionState.value.failedCount)
        assertTrue(executionOrder.indexOf("a4") > executionOrder.indexOf("a1"))
        assertTrue(executionOrder.indexOf("a4") > executionOrder.indexOf("a2"))
        assertTrue(executionOrder.indexOf("a10") > executionOrder.indexOf("a9"))
        assertTrue("Bounded semaphore cap of 2 must be respected", maxParallelObserved.get() <= 2)
        assertTrue(summary.contains("Completed 10/10"))
        assertEquals("COMPLETED", logs.logs.last().status)
    }

    @Test
    fun detectsDependencyCycleAndAbortsWithoutHanging() = runTest {
        val gateway = object : ActionExecutorGateway {
            override suspend fun executeAndVerify(
                action: PlannedAction,
                installedApps: List<InstalledAppInfo>,
                aliases: Map<String, String>
            ): ActionExecutionOutcome = ActionExecutionOutcome(true, true, "Should never run")
        }
        val logs = RecordingLogSink()
        val orchestrator = TaskOrchestrator(gateway, logs, uiStepSettleDelayMs = 0L, baseRetryBackoffMs = 0L)

        val cyclicPlan = TaskPlan(
            taskId = "task_cycle",
            intent = "multi_action",
            summary = "Cycle",
            actions = listOf(
                PlannedAction("s1", "check_battery", "", dependsOn = listOf("s2")),
                PlannedAction("s2", "check_storage", "", dependsOn = listOf("s1"))
            )
        )

        var finishedMsg = ""
        val job = orchestrator.executePlan(
            scope = this,
            plan = cyclicPlan,
            prompt = "Cyclic plan",
            settings = HumeraSettings(),
            installedApps = emptyList(),
            aliases = emptyMap()
        ) { finishedMsg = it }
        job.join()

        assertTrue(finishedMsg.contains("dependency cycle", ignoreCase = true))
        assertEquals(2, orchestrator.executionState.value.failedCount)
        assertEquals("FAILED", logs.logs.last().status)
    }

    @Test
    fun sensitiveActionWaitsForConfirmationAndHandlesApproveAndDeny() = runTest {
        val executedIds = mutableListOf<String>()
        val gateway = object : ActionExecutorGateway {
            override suspend fun executeAndVerify(
                action: PlannedAction,
                installedApps: List<InstalledAppInfo>,
                aliases: Map<String, String>
            ): ActionExecutionOutcome {
                executedIds.add(action.id)
                return ActionExecutionOutcome(true, verified = true, note = "Done")
            }
        }
        val logs = RecordingLogSink()
        val orchestrator = TaskOrchestrator(gateway, logs, uiStepSettleDelayMs = 0L, baseRetryBackoffMs = 0L)

        val plan = TaskPlan(
            taskId = "task_sensitive",
            intent = "multi_action",
            summary = "Send draft then go home",
            actions = listOf(
                PlannedAction("msg", "send_message_draft", "Alex", value = "Hello", risk = ActionRisk.HIGH),
                PlannedAction("home", "go_home", "", dependsOn = listOf("msg"))
            )
        )

        // Case 1: Denied
        val deniedJob = orchestrator.executePlan(
            scope = this,
            plan = plan,
            prompt = "Message Alex",
            settings = HumeraSettings(confirmSensitiveActions = true),
            installedApps = emptyList(),
            aliases = emptyMap()
        ) {}
        advanceUntilIdle()
        assertNotNull(orchestrator.executionState.value.pendingConfirmation)
        assertEquals(StepExecutionStatus.WAITING_CONFIRMATION, orchestrator.executionState.value.actions[0].status)

        orchestrator.confirmPendingSensitiveAction(false)
        deniedJob.join()

        assertTrue(executedIds.isEmpty())
        assertEquals(StepExecutionStatus.CANCELLED, orchestrator.executionState.value.actions[0].status)
        assertEquals(StepExecutionStatus.FAILED, orchestrator.executionState.value.actions[1].status)

        // Case 2: Approved
        val approvedJob = orchestrator.executePlan(
            scope = this,
            plan = plan,
            prompt = "Message Alex",
            settings = HumeraSettings(confirmSensitiveActions = true),
            installedApps = emptyList(),
            aliases = emptyMap()
        ) {}
        advanceUntilIdle()
        assertNotNull(orchestrator.executionState.value.pendingConfirmation)
        orchestrator.confirmPendingSensitiveAction(true)
        approvedJob.join()

        assertEquals(listOf("msg", "home"), executedIds)
        assertEquals(2, orchestrator.executionState.value.completedCount)
    }

    @Test
    fun taskCancellationStopsRemainingStepsAndMarksCancelled() = runTest {
        val gateway = object : ActionExecutorGateway {
            override suspend fun executeAndVerify(
                action: PlannedAction,
                installedApps: List<InstalledAppInfo>,
                aliases: Map<String, String>
            ): ActionExecutionOutcome {
                delay(1_000L)
                return ActionExecutionOutcome(true, true, "Finished")
            }
        }
        val logs = RecordingLogSink()
        val orchestrator = TaskOrchestrator(gateway, logs, uiStepSettleDelayMs = 0L, baseRetryBackoffMs = 0L)

        val plan = TaskPlan(
            taskId = "task_cancel",
            intent = "multi_action",
            summary = "Long run",
            actions = listOf(
                PlannedAction("a1", "open_app", "YouTube"),
                PlannedAction("a2", "scroll_down", "", dependsOn = listOf("a1"))
            )
        )

        val job = orchestrator.executePlan(
            scope = this,
            plan = plan,
            prompt = "Open YouTube and scroll",
            settings = HumeraSettings(),
            installedApps = emptyList(),
            aliases = emptyMap()
        ) {}
        delay(100L)
        orchestrator.cancelExecution()
        job.join()

        assertFalse(orchestrator.executionState.value.isRunning)
        assertTrue(orchestrator.executionState.value.actions.all { it.status == StepExecutionStatus.CANCELLED })
        assertTrue(logs.logs.any { it.status == "CANCELLED" })
    }

    @Test
    fun partialFailureRetriesTransientErrorAndNeverReportsUnverifiedActionAsSuccess() = runTest {
        val retryAttempts = AtomicInteger(0)
        val gateway = object : ActionExecutorGateway {
            override suspend fun executeAndVerify(
                action: PlannedAction,
                installedApps: List<InstalledAppInfo>,
                aliases: Map<String, String>
            ): ActionExecutionOutcome {
                return when (action.id) {
                    "flaky_ok" -> {
                        if (retryAttempts.incrementAndGet() == 1) {
                            ActionExecutionOutcome(false, verified = false, note = "Temporary UI miss")
                        } else {
                            ActionExecutionOutcome(true, verified = true, note = "Recovered on retry")
                        }
                    }
                    "unverified_fail" -> ActionExecutionOutcome(true, verified = false, note = "Sent command without verification")
                    "dependent_on_unverified" -> ActionExecutionOutcome(true, verified = true, note = "Should be skipped")
                    else -> ActionExecutionOutcome(true, verified = true, note = "OK")
                }
            }
        }
        val logs = RecordingLogSink()
        val orchestrator = TaskOrchestrator(gateway, logs, uiStepSettleDelayMs = 0L, baseRetryBackoffMs = 10L)

        val plan = TaskPlan(
            taskId = "task_partial",
            intent = "multi_action",
            summary = "Partial test",
            actions = listOf(
                PlannedAction("flaky_ok", "check_battery", ""),
                PlannedAction("unverified_fail", "set_volume", "", value = "80"),
                PlannedAction("dependent_on_unverified", "scroll_down", "", dependsOn = listOf("unverified_fail"))
            )
        )

        val job = orchestrator.executePlan(
            scope = this,
            plan = plan,
            prompt = "Partial plan",
            settings = HumeraSettings(retryCount = 1),
            installedApps = emptyList(),
            aliases = emptyMap()
        ) {}
        job.join()

        val byId = orchestrator.executionState.value.actions.associateBy { it.id }
        assertEquals(StepExecutionStatus.COMPLETED, byId["flaky_ok"]?.status)
        assertEquals(StepExecutionStatus.FAILED, byId["unverified_fail"]?.status)
        assertTrue(byId["unverified_fail"]?.resultNote?.contains("Unverified") == true)
        assertEquals(StepExecutionStatus.FAILED, byId["dependent_on_unverified"]?.status)
        assertEquals("PARTIAL", logs.logs.last().status)
    }

    @Test
    fun actionTimeoutMarksStepFailedInsteadOfAbortingWholePlan() = runTest {
        val gateway = object : ActionExecutorGateway {
            override suspend fun executeAndVerify(
                action: PlannedAction,
                installedApps: List<InstalledAppInfo>,
                aliases: Map<String, String>
            ): ActionExecutionOutcome {
                if (action.id == "slow") {
                    delay(5_000L)
                }
                return ActionExecutionOutcome(true, verified = true, note = "Fast OK")
            }
        }
        val logs = RecordingLogSink()
        val orchestrator = TaskOrchestrator(gateway, logs, uiStepSettleDelayMs = 0L, baseRetryBackoffMs = 0L)

        val plan = TaskPlan(
            taskId = "task_timeout",
            intent = "multi_action",
            summary = "Timeout test",
            actions = listOf(
                PlannedAction("slow", "check_battery", ""),
                PlannedAction("fast", "check_storage", "")
            )
        )

        val job = orchestrator.executePlan(
            scope = this,
            plan = plan,
            prompt = "Check battery and storage",
            settings = HumeraSettings(actionTimeoutSeconds = 1, retryCount = 0),
            installedApps = emptyList(),
            aliases = emptyMap()
        ) {}
        job.join()

        val byId = orchestrator.executionState.value.actions.associateBy { it.id }
        assertEquals(StepExecutionStatus.FAILED, byId["slow"]?.status)
        assertEquals(StepExecutionStatus.COMPLETED, byId["fast"]?.status)
        assertEquals("PARTIAL", logs.logs.last().status)
    }
}

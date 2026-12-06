package com.example.ui.automation

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Cancel
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.LockOpen
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material.icons.filled.Security
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.core.database.AutomationLogEntity
import com.example.domain.models.ActionRisk
import com.example.domain.models.AutomationLatencyMetrics
import com.example.domain.models.FusedScreenSnapshot
import com.example.domain.models.PendingUnlockTask
import com.example.domain.models.PlannedAction
import com.example.domain.models.ScreenContext
import com.example.domain.models.ScreenVisionState
import com.example.domain.models.ScreenVisionStatus
import com.example.domain.models.StepExecutionStatus
import com.example.domain.models.TaskExecutionState
import com.example.ui.components.HumeraGlassCard
import com.example.ui.components.StatusPillBadge
import com.example.ui.theme.AlertCrimson
import com.example.ui.theme.AmberWarning
import com.example.ui.theme.DeepGlassSurface
import com.example.ui.theme.ElectricBlue
import com.example.ui.theme.GlassBorderCyan
import com.example.ui.theme.GlassBorderSubtle
import com.example.ui.theme.HoloMint
import com.example.ui.theme.MutedSlate
import com.example.ui.theme.NeonCyan
import com.example.ui.theme.ObsidianVoid
import com.example.ui.theme.PlasmaViolet
import com.example.ui.theme.StarlightWhite
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun AutomationScreen(
    taskState: TaskExecutionState,
    automationLogs: List<AutomationLogEntity>,
    isAccessibilityConnected: Boolean,
    isScreenProjectionActive: Boolean,
    onRunMultiCommand: (String) -> Unit,
    onCancelTasks: () -> Unit,
    onOpenAccessibilitySettings: () -> Unit,
    onRequestScreenVision: () -> Unit,
    onClearLogs: () -> Unit,
    screenVisionStatus: ScreenVisionStatus = ScreenVisionStatus(),
    fusedScreenSnapshot: FusedScreenSnapshot? = null,
    latestScreenContext: ScreenContext? = null,
    pendingUnlockTask: PendingUnlockTask? = null,
    onEmergencyStop: () -> Unit = onCancelTasks,
    onPauseScreenVision: () -> Unit = {},
    onResumeScreenVision: () -> Unit = {},
    onStopScreenVision: () -> Unit = {},
    onCancelPendingUnlockTask: () -> Unit = {}
) {
    var multiCommandText by remember { mutableStateOf("") }

    val routinePresets = remember {
        listOf(
            "ChatGPT kholo aur usme hello how are you likh kar bhej do",
            "Instagram kholo aur halim_dev search karke follow kar do",
            "Screen par abhi kya dikh raha hai?",
            "YouTube kholo aur lofi music search karo",
            "Phone lock karo",
            "Check battery, check network status, and set volume to 40%"
        )
    }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .background(ObsidianVoid)
            .testTag("automation_control_center"),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        // HEADER + EMERGENCY STOP
        item {
            Column {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            "AUTOMATION CONTROL CENTER",
                            style = MaterialTheme.typography.headlineSmall,
                            color = StarlightWhite
                        )
                        Spacer(Modifier.height(2.dp))
                        Text(
                            text = "Real-time 4-layer screen vision, dynamic UI recovery & safe voice workflows.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
                Spacer(Modifier.height(10.dp))
                Row(
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    StatusPillBadge(
                        label = if (isAccessibilityConnected) "ACCESSIBILITY ON" else "ACCESSIBILITY OFF",
                        dotColor = if (isAccessibilityConnected) HoloMint else AmberWarning,
                        modifier = Modifier.clickable { onOpenAccessibilitySettings() }
                    )
                    StatusPillBadge(
                        label = "VISION ${screenVisionStatus.state.label}",
                        dotColor = when (screenVisionStatus.state) {
                            ScreenVisionState.ACTIVE -> HoloMint
                            ScreenVisionState.PAUSED -> AmberWarning
                            ScreenVisionState.OFF -> MutedSlate
                        },
                        modifier = Modifier.clickable { onRequestScreenVision() }
                    )
                }
                Spacer(Modifier.height(10.dp))
                Button(
                    onClick = onEmergencyStop,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = AlertCrimson,
                        contentColor = StarlightWhite
                    ),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("automation_emergency_stop")
                ) {
                    Icon(Icons.Default.Warning, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text("EMERGENCY STOP — HALT ALL TASKS & VOICE")
                }
            }
        }

        // LIVE SCREEN VISION & CONTEXT CARD
        item {
            ScreenVisionLiveCard(
                screenVisionStatus = screenVisionStatus,
                fusedScreenSnapshot = fusedScreenSnapshot,
                latestScreenContext = latestScreenContext,
                isScreenProjectionActive = isScreenProjectionActive,
                onRequestScreenVision = onRequestScreenVision,
                onPauseScreenVision = onPauseScreenVision,
                onResumeScreenVision = onResumeScreenVision,
                onStopScreenVision = onStopScreenVision
            )
        }

        // PENDING UNLOCK-RESUME BANNER
        if (pendingUnlockTask != null) {
            item {
                HumeraGlassCard(
                    borderColor = AmberWarning.copy(alpha = 0.8f),
                    modifier = Modifier.testTag("pending_unlock_task_card")
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Default.LockOpen, contentDescription = null, tint = AmberWarning)
                            Spacer(Modifier.width(8.dp))
                            Text("WAITING FOR UNLOCK", style = MaterialTheme.typography.labelLarge, color = AmberWarning)
                        }
                        OutlinedButton(
                            onClick = onCancelPendingUnlockTask,
                            colors = ButtonDefaults.outlinedButtonColors(contentColor = AlertCrimson),
                            modifier = Modifier.testTag("cancel_pending_unlock_button")
                        ) {
                            Text("Cancel")
                        }
                    }
                    Spacer(Modifier.height(6.dp))
                    Text(
                        text = "Queued after unlock: \"${pendingUnlockTask.commandText}\"",
                        style = MaterialTheme.typography.bodyMedium,
                        color = StarlightWhite
                    )
                    Text(
                        text = "Authenticate on Android's native lock screen to automatically resume.",
                        style = MaterialTheme.typography.labelSmall,
                        color = MutedSlate
                    )
                }
            }
        }

        // COMMAND COMPOSER & MULTILINGUAL ROUTINES
        item {
            HumeraGlassCard {
                Text("VOICE & MULTI-COMMAND PLANNER", style = MaterialTheme.typography.labelLarge, color = NeonCyan)
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(
                    value = multiCommandText,
                    onValueChange = { multiCommandText = it },
                    placeholder = { Text("e.g. ChatGPT kholo aur hello bhej do • Instagram search & follow") },
                    minLines = 2,
                    maxLines = 4,
                    shape = RoundedCornerShape(14.dp),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = NeonCyan,
                        unfocusedBorderColor = GlassBorderSubtle,
                        focusedTextColor = StarlightWhite,
                        unfocusedTextColor = StarlightWhite
                    ),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("automation_command_input")
                )
                Spacer(Modifier.height(10.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Button(
                        onClick = {
                            if (multiCommandText.isNotBlank()) {
                                val cmd = multiCommandText
                                multiCommandText = ""
                                onRunMultiCommand(cmd)
                            }
                        },
                        enabled = multiCommandText.isNotBlank(),
                        colors = ButtonDefaults.buttonColors(containerColor = NeonCyan, contentColor = ObsidianVoid),
                        modifier = Modifier
                            .weight(1f)
                            .testTag("automation_execute_button")
                    ) {
                        Icon(Icons.Default.PlayArrow, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Plan & Execute")
                    }
                    if (taskState.isRunning) {
                        OutlinedButton(
                            onClick = onCancelTasks,
                            colors = ButtonDefaults.outlinedButtonColors(contentColor = AlertCrimson),
                            modifier = Modifier.testTag("automation_cancel_button")
                        ) {
                            Icon(Icons.Default.Cancel, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(4.dp))
                            Text("Cancel")
                        }
                    }
                }

                Spacer(Modifier.height(10.dp))
                Text("QUICK AUTOMATION ROUTINES", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Spacer(Modifier.height(6.dp))
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    routinePresets.forEach { preset ->
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(12.dp))
                                .background(ObsidianVoid.copy(alpha = 0.8f))
                                .border(1.dp, GlassBorderSubtle, RoundedCornerShape(12.dp))
                                .clickable { onRunMultiCommand(preset) }
                                .padding(horizontal = 12.dp, vertical = 8.dp)
                        ) {
                            Text(
                                text = preset.take(44) + if (preset.length > 44) "…" else "",
                                style = MaterialTheme.typography.labelSmall,
                                color = NeonCyan
                            )
                        }
                    }
                }
            }
        }

        // ACTIVE / LATEST EXECUTION QUEUE + STAGE LATENCY TELEMETRY
        if (taskState.totalCount > 0 || taskState.currentVoiceCommand.isNotBlank()) {
            item {
                HumeraGlassCard(borderColor = if (taskState.isRunning) HoloMint else GlassBorderCyan) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = if (taskState.totalCount > 0) "${taskState.totalCount} STEPS IN PLAN" else "LAST VOICE COMMAND",
                            style = MaterialTheme.typography.labelLarge,
                            color = HoloMint
                        )
                        if (taskState.totalCount > 0) {
                            Text(
                                text = "${(taskState.progress * 100).toInt()}%",
                                style = MaterialTheme.typography.labelMedium,
                                color = NeonCyan
                            )
                        }
                    }
                    if (taskState.currentVoiceCommand.isNotBlank()) {
                        Spacer(Modifier.height(4.dp))
                        Text(
                            text = "Command: \"${taskState.currentVoiceCommand}\"",
                            style = MaterialTheme.typography.bodyMedium,
                            color = StarlightWhite,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    taskState.currentAction?.let { active ->
                        Spacer(Modifier.height(4.dp))
                        Text(
                            text = "Active Step: ${active.label.ifBlank { active.type }}",
                            style = MaterialTheme.typography.labelMedium,
                            color = NeonCyan
                        )
                    }
                    if (taskState.lastActionResultNote.isNotBlank()) {
                        Spacer(Modifier.height(4.dp))
                        Text(
                            text = "Last Result: ${taskState.lastActionResultNote}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    if (taskState.totalCount > 0) {
                        Spacer(Modifier.height(8.dp))
                        LinearProgressIndicator(
                            progress = { taskState.progress.coerceIn(0f, 1f) },
                            color = HoloMint,
                            trackColor = ObsidianVoid,
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(7.dp)
                                .clip(RoundedCornerShape(50))
                        )
                        Spacer(Modifier.height(10.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            MetricCounter("DONE", taskState.completedCount, HoloMint)
                            MetricCounter("PENDING", taskState.pendingCount, ElectricBlue)
                            MetricCounter("FAILED", taskState.failedCount, AlertCrimson)
                        }
                    }
                    taskState.latencyMetrics?.let { metrics ->
                        Spacer(Modifier.height(10.dp))
                        LatencyMetricsStrip(metrics)
                    }
                }
            }

            items(taskState.actions, key = { "${taskState.taskId}_${it.id}" }) { step ->
                PlannedStepCard(step)
            }
        }

        // EXECUTION LOGS HISTORY
        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("EXECUTION HISTORY", style = MaterialTheme.typography.labelLarge, color = NeonCyan)
                if (automationLogs.isNotEmpty()) {
                    IconButton(onClick = onClearLogs, modifier = Modifier.testTag("clear_logs_button")) {
                        Icon(Icons.Default.DeleteOutline, contentDescription = "Clear logs", tint = MutedSlate)
                    }
                }
            }
        }

        if (automationLogs.isEmpty()) {
            item {
                HumeraGlassCard(borderColor = GlassBorderSubtle) {
                    Text(
                        text = "No task runs recorded yet. Try a preset routine or enter a multi-step voice command above.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        } else {
            items(automationLogs, key = { it.id }) { log ->
                ExecutionLogCard(log)
            }
        }
    }
}

@Composable
private fun ScreenVisionLiveCard(
    screenVisionStatus: ScreenVisionStatus,
    fusedScreenSnapshot: FusedScreenSnapshot?,
    latestScreenContext: ScreenContext?,
    isScreenProjectionActive: Boolean,
    onRequestScreenVision: () -> Unit,
    onPauseScreenVision: () -> Unit,
    onResumeScreenVision: () -> Unit,
    onStopScreenVision: () -> Unit
) {
    val activeApp = fusedScreenSnapshot?.applicationName?.ifBlank { fusedScreenSnapshot.packageName }
        ?: latestScreenContext?.applicationName?.ifBlank { latestScreenContext.packageName }
        ?: screenVisionStatus.capturedAppLabel
    val screenTitle = fusedScreenSnapshot?.screenTitle?.ifBlank { latestScreenContext?.screenTitle.orEmpty() }
        ?: latestScreenContext?.screenTitle.orEmpty()

    HumeraGlassCard(
        borderColor = if (isScreenProjectionActive) HoloMint.copy(alpha = 0.65f) else GlassBorderSubtle,
        modifier = Modifier.testTag("automation_screen_vision_card")
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Default.Visibility, contentDescription = null, tint = NeonCyan, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text("LIVE SCREEN VISION", style = MaterialTheme.typography.labelLarge, color = NeonCyan)
            }
            Text(
                text = "${screenVisionStatus.framesCapturedCount} frames • ${screenVisionStatus.skippedIdenticalFramesCount} skipped",
                style = MaterialTheme.typography.labelSmall,
                color = MutedSlate
            )
        }
        Spacer(Modifier.height(6.dp))
        Text(
            text = "Current App: $activeApp" + if (screenTitle.isNotBlank()) " — $screenTitle" else "",
            style = MaterialTheme.typography.bodyMedium,
            color = StarlightWhite,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis
        )
        Text(
            text = "Accessibility Controls: ${latestScreenContext?.interactiveElements?.size ?: 0} • Visual Boxes: ${fusedScreenSnapshot?.visualElements?.size ?: 0} • Adaptive Interval: ${screenVisionStatus.adaptiveIntervalMs}ms",
            style = MaterialTheme.typography.labelSmall,
            color = MutedSlate
        )
        Spacer(Modifier.height(8.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            if (!isScreenProjectionActive) {
                OutlinedButton(
                    onClick = onRequestScreenVision,
                    modifier = Modifier.weight(1f).testTag("automation_start_vision_button")
                ) {
                    Icon(Icons.Default.PlayArrow, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("Start Vision")
                }
            } else {
                if (screenVisionStatus.state == ScreenVisionState.PAUSED) {
                    OutlinedButton(
                        onClick = onResumeScreenVision,
                        modifier = Modifier.weight(1f)
                    ) {
                        Icon(Icons.Default.PlayArrow, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("Resume")
                    }
                } else {
                    OutlinedButton(
                        onClick = onPauseScreenVision,
                        modifier = Modifier.weight(1f)
                    ) {
                        Icon(Icons.Default.Pause, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("Pause")
                    }
                }
                OutlinedButton(
                    onClick = onStopScreenVision,
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = AlertCrimson),
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(Icons.Default.Stop, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("Stop")
                }
            }
        }
    }
}

@Composable
private fun LatencyMetricsStrip(metrics: AutomationLatencyMetrics) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(ObsidianVoid.copy(alpha = 0.78f))
            .border(1.dp, GlassBorderSubtle, RoundedCornerShape(10.dp))
            .padding(horizontal = 10.dp, vertical = 8.dp)
            .testTag("automation_latency_strip")
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Default.Speed, contentDescription = null, tint = ElectricBlue, modifier = Modifier.size(14.dp))
            Spacer(Modifier.width(6.dp))
            Text("STAGE LATENCY TELEMETRY", style = MaterialTheme.typography.labelSmall, color = ElectricBlue)
        }
        Spacer(Modifier.height(4.dp))
        val parts = buildList {
            metrics.intentParsingMs?.let { add("Plan ${it}ms") }
            metrics.actionExecutionMs?.let { add("Exec ${it}ms") }
            metrics.verificationMs?.let { add("Verify ${it}ms") }
            metrics.totalTaskCompletionMs?.let { add("Total ${it}ms") }
        }
        Text(
            text = if (parts.isEmpty()) "Measuring stage latencies…" else parts.joinToString(" • "),
            style = MaterialTheme.typography.labelSmall,
            color = StarlightWhite
        )
    }
}

@Composable
private fun MetricCounter(label: String, value: Int, color: Color) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(value.toString(), style = MaterialTheme.typography.titleLarge, color = color)
        Text(label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun PlannedStepCard(step: PlannedAction) {
    val (statusColor, statusLabel) = when (step.status) {
        StepExecutionStatus.COMPLETED -> HoloMint to "DONE"
        StepExecutionStatus.RUNNING -> NeonCyan to "RUNNING"
        StepExecutionStatus.WAITING_CONFIRMATION -> AmberWarning to "CONFIRM"
        StepExecutionStatus.FAILED -> AlertCrimson to "FAILED"
        StepExecutionStatus.CANCELLED -> MutedSlate to "CANCELLED"
        StepExecutionStatus.PENDING -> ElectricBlue to "PENDING"
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(DeepGlassSurface)
            .border(1.dp, statusColor.copy(alpha = 0.55f), RoundedCornerShape(16.dp))
            .padding(14.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(modifier = Modifier.size(28.dp), contentAlignment = Alignment.Center) {
            when (step.status) {
                StepExecutionStatus.RUNNING -> CircularProgressIndicator(
                    color = NeonCyan,
                    strokeWidth = 2.dp,
                    modifier = Modifier.size(22.dp)
                )
                StepExecutionStatus.COMPLETED -> Icon(Icons.Default.CheckCircle, contentDescription = null, tint = HoloMint)
                StepExecutionStatus.FAILED -> Icon(Icons.Default.ErrorOutline, contentDescription = null, tint = AlertCrimson)
                StepExecutionStatus.WAITING_CONFIRMATION -> Icon(Icons.Default.Security, contentDescription = null, tint = AmberWarning)
                StepExecutionStatus.CANCELLED -> Icon(Icons.Default.Cancel, contentDescription = null, tint = MutedSlate)
                StepExecutionStatus.PENDING -> Icon(Icons.Default.Schedule, contentDescription = null, tint = ElectricBlue)
            }
        }
        Spacer(Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = step.label,
                    style = MaterialTheme.typography.titleMedium,
                    color = StarlightWhite,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f).padding(end = 8.dp)
                )
                Text(statusLabel, style = MaterialTheme.typography.labelSmall, color = statusColor)
            }
            Spacer(Modifier.height(3.dp))
            val meta = buildString {
                append(step.type)
                if (step.dependsOn.isNotEmpty()) append(" • after ${step.dependsOn.joinToString(",")}")
                if (step.risk == ActionRisk.HIGH) append(" • HIGH RISK")
            }
            Text(meta, style = MaterialTheme.typography.labelSmall, color = PlasmaViolet)
            if (step.resultNote.isNotBlank()) {
                Spacer(Modifier.height(4.dp))
                Text(step.resultNote, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

@Composable
private fun ExecutionLogCard(log: AutomationLogEntity) {
    val fmt = remember { SimpleDateFormat("MMM dd • HH:mm", Locale.getDefault()) }
    val badgeColor = when (log.status) {
        "COMPLETED" -> HoloMint
        "PARTIAL" -> AmberWarning
        "CANCELLED" -> MutedSlate
        else -> AlertCrimson
    }
    HumeraGlassCard(borderColor = GlassBorderSubtle) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(log.status, style = MaterialTheme.typography.labelMedium, color = badgeColor)
            Text(fmt.format(Date(log.timestamp)), style = MaterialTheme.typography.labelSmall, color = MutedSlate)
        }
        Spacer(Modifier.height(4.dp))
        Text(log.prompt, style = MaterialTheme.typography.titleMedium, color = StarlightWhite)
        Spacer(Modifier.height(4.dp))
        Text(
            text = "${log.completedSteps}/${log.totalSteps} completed • ${log.failedSteps} failed",
            style = MaterialTheme.typography.labelSmall,
            color = NeonCyan
        )
    }
}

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
import androidx.compose.material.icons.filled.HourglassTop
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material.icons.filled.Security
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
import com.example.domain.models.PlannedAction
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
    onClearLogs: () -> Unit
) {
    var multiCommandText by remember { mutableStateOf("") }

    val routinePresets = remember {
        listOf(
            "Check battery, check available storage, and set volume to 40%",
            "Chrome kholo, Google par weather search karo, aur volume 50 percent kar do",
            "Check battery, open Wi-Fi settings, and open Notifications shade",
            "Draft a WhatsApp message to Alex saying I'll be there in 10 minutes"
        )
    }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .background(ObsidianVoid),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        item {
            Column {
                Text("TASK ORCHESTRATOR", style = MaterialTheme.typography.headlineMedium, color = StarlightWhite)
                Spacer(Modifier.height(4.dp))
                Text(
                    text = "Decompose up to 10 chained commands with dependency order & safety gates.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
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
                        label = if (isScreenProjectionActive) "SCREEN VISION ON" else "SCREEN VISION OFF",
                        dotColor = if (isScreenProjectionActive) HoloMint else MutedSlate,
                        modifier = Modifier.clickable { onRequestScreenVision() }
                    )
                }
            }
        }

        // Command composer
        item {
            HumeraGlassCard {
                Text("MULTI-COMMAND PLANNER", style = MaterialTheme.typography.labelLarge, color = NeonCyan)
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(
                    value = multiCommandText,
                    onValueChange = { multiCommandText = it },
                    placeholder = { Text("e.g. Check battery, open Chrome, search weather, set volume 40%") },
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
                Text("QUICK ROUTINES", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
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
                            Text(preset.take(44) + if (preset.length > 44) "…" else "", style = MaterialTheme.typography.labelSmall, color = NeonCyan)
                        }
                    }
                }
            }
        }

        // Active / Latest Execution Queue
        if (taskState.totalCount > 0) {
            item {
                HumeraGlassCard(borderColor = if (taskState.isRunning) HoloMint else GlassBorderCyan) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "${taskState.totalCount} TASKS DETECTED",
                            style = MaterialTheme.typography.labelLarge,
                            color = HoloMint
                        )
                        Text(
                            text = "${(taskState.progress * 100).toInt()}%",
                            style = MaterialTheme.typography.labelMedium,
                            color = NeonCyan
                        )
                    }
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
            }

            items(taskState.actions, key = { "${taskState.taskId}_${it.id}" }) { step ->
                PlannedStepCard(step)
            }
        }

        // Execution Logs History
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
                        text = "No task runs recorded yet. Try a preset routine or enter a multi-step command above.",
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

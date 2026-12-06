package com.example.ui.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.RestartAlt
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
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
import com.example.ai.gemini.GeminiCatalogueSnapshot
import com.example.ai.gemini.GeminiRuntimeTelemetry
import com.example.domain.models.HumeraSettings
import com.example.ui.components.HumeraGlassCard
import com.example.ui.theme.AlertCrimson
import com.example.ui.theme.AmberWarning
import com.example.ui.theme.ElectricBlue
import com.example.ui.theme.GlassBorderSubtle
import com.example.ui.theme.HoloMint
import com.example.ui.theme.MutedSlate
import com.example.ui.theme.NeonCyan
import com.example.ui.theme.ObsidianVoid
import com.example.ui.theme.SolarGold
import com.example.ui.theme.StarlightWhite
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun GeminiModelDashboardSection(
    settings: HumeraSettings,
    catalogue: GeminiCatalogueSnapshot,
    telemetry: GeminiRuntimeTelemetry,
    isTestingModel: Boolean,
    modelTestBanner: String?,
    onUpdateSettings: ((HumeraSettings) -> HumeraSettings) -> Unit,
    onRefreshModels: () -> Unit,
    onTestSelectedModel: (String) -> Unit,
    onResetModelHealth: () -> Unit
) {
    val timeFormatter = remember { SimpleDateFormat("HH:mm:ss", Locale.getDefault()) }
    var priorityDraft by remember(settings.preferredModelPriority) {
        mutableStateOf(settings.preferredModelPriority)
    }

    HumeraGlassCard(borderColor = NeonCyan.copy(alpha = 0.45f)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.weight(1f)) {
                Icon(Icons.Default.AutoAwesome, contentDescription = null, tint = NeonCyan)
                Spacer(Modifier.width(8.dp))
                Text(
                    text = "GEMINI MODEL MANAGEMENT",
                    style = MaterialTheme.typography.labelLarge,
                    color = NeonCyan,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            Text(
                text = if (settings.autoModelSwitchEnabled) "AUTO-FAILOVER ON" else "FIXED MODEL",
                style = MaterialTheme.typography.labelSmall,
                color = if (settings.autoModelSwitchEnabled) HoloMint else AmberWarning
            )
        }

        Spacer(Modifier.height(6.dp))
        Text(
            text = "Live discovery from generativelanguage.googleapis.com/v1beta/models with multi-model failover and actual response modelVersion tracking.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )

        Spacer(Modifier.height(10.dp))

        // Live runtime telemetry card
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(14.dp))
                .background(ObsidianVoid.copy(alpha = 0.84f))
                .border(1.dp, GlassBorderSubtle, RoundedCornerShape(14.dp))
                .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            TelemetryRow("Selected Primary", settings.selectedModel, NeonCyan)
            TelemetryRow(
                "Active / Last Succeeded",
                telemetry.lastSuccessfulModelId.ifBlank { "No completed Gemini call yet" },
                if (telemetry.lastSuccessfulModelId.isNotBlank()) HoloMint else MutedSlate
            )
            TelemetryRow(
                "Actual Model Version",
                telemetry.lastActualModelVersion,
                if (telemetry.lastActualModelVersion.startsWith("Actual model version")) AmberWarning else SolarGold
            )
            TelemetryRow(
                "Requests (OK / Fail)",
                "${telemetry.totalSuccessRequests} OK  •  ${telemetry.totalFailedRequests} Fail",
                StarlightWhite
            )
            TelemetryRow(
                "Last Latency / Time",
                if (telemetry.lastSuccessAtMs > 0L) {
                    "${telemetry.lastLatencyMs}ms  •  ${timeFormatter.format(Date(telemetry.lastSuccessAtMs))}"
                } else {
                    "—"
                },
                MaterialTheme.colorScheme.onSurfaceVariant
            )
            if (!telemetry.lastFallbackReason.isNullOrBlank()) {
                TelemetryRow("Last Failover Reason", telemetry.lastFallbackReason, AmberWarning)
            }
            if (telemetry.lastModelError.isNotBlank()) {
                Spacer(Modifier.height(2.dp))
                Text(
                    text = "Last Error: ${telemetry.lastModelError}",
                    style = MaterialTheme.typography.labelSmall,
                    color = AlertCrimson
                )
            }
        }

        Spacer(Modifier.height(10.dp))

        // Action Buttons: Refresh Models + Test Selected Model + Reset Health
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Button(
                onClick = onRefreshModels,
                enabled = !catalogue.isRefreshing,
                colors = ButtonDefaults.buttonColors(containerColor = NeonCyan, contentColor = ObsidianVoid),
                modifier = Modifier
                    .weight(1f)
                    .testTag("refresh_gemini_models_button")
            ) {
                if (catalogue.isRefreshing) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(16.dp),
                        strokeWidth = 2.dp,
                        color = ObsidianVoid
                    )
                    Spacer(Modifier.width(6.dp))
                    Text("Refreshing...", maxLines = 1, overflow = TextOverflow.Ellipsis)
                } else {
                    Icon(Icons.Default.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("Refresh Models", maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }

            OutlinedButton(
                onClick = { onTestSelectedModel(settings.selectedModel) },
                enabled = !isTestingModel,
                modifier = Modifier
                    .weight(1f)
                    .testTag("test_gemini_model_button")
            ) {
                if (isTestingModel) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(16.dp),
                        strokeWidth = 2.dp,
                        color = SolarGold
                    )
                    Spacer(Modifier.width(6.dp))
                    Text("Testing...", maxLines = 1, overflow = TextOverflow.Ellipsis)
                } else {
                    Icon(Icons.Default.PlayArrow, contentDescription = null, modifier = Modifier.size(16.dp), tint = SolarGold)
                    Spacer(Modifier.width(4.dp))
                    Text("Test Model", color = SolarGold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }

        if (telemetry.unavailableModelIds.isNotEmpty() || telemetry.totalFailedRequests > 0) {
            Spacer(Modifier.height(6.dp))
            OutlinedButton(
                onClick = onResetModelHealth,
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("reset_model_health_button")
            ) {
                Icon(Icons.Default.RestartAlt, contentDescription = null, modifier = Modifier.size(16.dp), tint = HoloMint)
                Spacer(Modifier.width(6.dp))
                Text("Reset Model Cooldowns & Health", color = HoloMint)
            }
        }

        if (!modelTestBanner.isNullOrBlank()) {
            Spacer(Modifier.height(8.dp))
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(10.dp))
                    .background(ElectricBlue.copy(alpha = 0.16f))
                    .border(1.dp, NeonCyan.copy(alpha = 0.45f), RoundedCornerShape(10.dp))
                    .padding(10.dp)
            ) {
                Text(
                    text = modelTestBanner,
                    style = MaterialTheme.typography.bodySmall,
                    color = StarlightWhite
                )
            }
        }

        if (!catalogue.lastDiscoveryError.isNullOrBlank()) {
            Spacer(Modifier.height(6.dp))
            Text(
                text = "Discovery warning: ${catalogue.lastDiscoveryError}",
                style = MaterialTheme.typography.labelSmall,
                color = AmberWarning
            )
        }

        // Discovered Live Models List
        Spacer(Modifier.height(10.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = "DISCOVERED LIVE MODELS (${catalogue.discoveredModels.size})",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            if (catalogue.lastRefreshedAtMs > 0L) {
                Text(
                    text = "Synced ${timeFormatter.format(Date(catalogue.lastRefreshedAtMs))}",
                    style = MaterialTheme.typography.labelSmall,
                    color = HoloMint
                )
            }
        }
        Spacer(Modifier.height(6.dp))

        if (catalogue.discoveredModels.isEmpty()) {
            Text(
                text = "No live models cached yet. Tap 'Refresh Models' after adding a Gemini API key to fetch available models for your key.",
                style = MaterialTheme.typography.bodySmall,
                color = MutedSlate
            )
        } else {
            Row(
                modifier = Modifier.horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                catalogue.discoveredModels.forEach { model ->
                    val isSelected = settings.selectedModel.equals(model.modelId, ignoreCase = true)
                    val isUnavailable = model.modelId in telemetry.unavailableModelIds
                    val accent = when {
                        isUnavailable -> AlertCrimson
                        isSelected -> HoloMint
                        else -> NeonCyan
                    }
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier
                            .clip(RoundedCornerShape(50))
                            .background(if (isSelected) accent.copy(alpha = 0.2f) else ObsidianVoid.copy(alpha = 0.8f))
                            .border(1.dp, if (isSelected || isUnavailable) accent else GlassBorderSubtle, RoundedCornerShape(50))
                            .clickable {
                                onUpdateSettings { it.copy(selectedModel = model.modelId) }
                            }
                            .padding(horizontal = 12.dp, vertical = 7.dp)
                    ) {
                        if (isSelected) {
                            Icon(
                                Icons.Default.CheckCircle,
                                contentDescription = null,
                                tint = HoloMint,
                                modifier = Modifier.size(14.dp)
                            )
                            Spacer(Modifier.width(4.dp))
                        }
                        Text(
                            text = model.modelId,
                            style = MaterialTheme.typography.labelSmall,
                            color = if (isSelected || isUnavailable) accent else StarlightWhite
                        )
                    }
                }
            }
        }

        if (telemetry.unavailableModelIds.isNotEmpty()) {
            Spacer(Modifier.height(8.dp))
            Text(
                text = "COOLED DOWN / UNAVAILABLE: ${telemetry.unavailableModelIds.joinToString(", ")}",
                style = MaterialTheme.typography.labelSmall,
                color = AlertCrimson
            )
        }

        Spacer(Modifier.height(12.dp))

        // Automatic Model Switching Toggle
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
                Text(
                    text = "Automatic Model Switching",
                    style = MaterialTheme.typography.titleMedium,
                    color = StarlightWhite
                )
                Text(
                    text = "Automatically switch across eligible live Gemini models and API keys on 404, 429, quota, or 5xx errors.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Switch(
                checked = settings.autoModelSwitchEnabled,
                onCheckedChange = { enabled ->
                    onUpdateSettings { it.copy(autoModelSwitchEnabled = enabled) }
                },
                colors = SwitchDefaults.colors(checkedThumbColor = ObsidianVoid, checkedTrackColor = HoloMint),
                modifier = Modifier.testTag("toggle_auto_model_switch")
            )
        }

        Spacer(Modifier.height(10.dp))

        // Preferred Model Priority Order
        OutlinedTextField(
            value = priorityDraft,
            onValueChange = { priorityDraft = it },
            label = { Text("Preferred Fallback Priority (comma-separated)") },
            minLines = 2,
            maxLines = 3,
            colors = OutlinedTextFieldDefaults.colors(
                focusedBorderColor = NeonCyan,
                unfocusedBorderColor = GlassBorderSubtle,
                focusedTextColor = StarlightWhite,
                unfocusedTextColor = StarlightWhite
            ),
            modifier = Modifier
                .fillMaxWidth()
                .testTag("preferred_model_priority_input")
        )
        Spacer(Modifier.height(6.dp))
        OutlinedButton(
            onClick = {
                onUpdateSettings { it.copy(preferredModelPriority = priorityDraft.trim()) }
            },
            modifier = Modifier.fillMaxWidth()
        ) {
            Text("Save Fallback Priority Order")
        }

        Spacer(Modifier.height(10.dp))
        DashboardSliderRow(
            title = "Max Fallback Attempts",
            valueLabel = "${settings.maxFallbackAttempts} attempts",
            value = settings.maxFallbackAttempts.toFloat(),
            range = 1f..12f,
            onChange = { v -> onUpdateSettings { it.copy(maxFallbackAttempts = v.toInt().coerceIn(1, 12)) } }
        )
        DashboardSliderRow(
            title = "Rate-Limit Cooldown",
            valueLabel = "${settings.rateLimitCooldownSeconds}s",
            value = settings.rateLimitCooldownSeconds.toFloat(),
            range = 10f..120f,
            onChange = { v -> onUpdateSettings { it.copy(rateLimitCooldownSeconds = (v.toInt() / 5 * 5).coerceIn(10, 120)) } }
        )
        DashboardSliderRow(
            title = "Model Catalogue Cache TTL",
            valueLabel = "${settings.modelCacheTtlMinutes} min",
            value = settings.modelCacheTtlMinutes.toFloat(),
            range = 5f..120f,
            onChange = { v -> onUpdateSettings { it.copy(modelCacheTtlMinutes = (v.toInt() / 5 * 5).coerceIn(5, 120)) } }
        )
    }
}

@Composable
private fun TelemetryRow(label: String, value: String, valueColor: Color) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.Top
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(end = 8.dp)
        )
        Text(
            text = value,
            style = MaterialTheme.typography.labelSmall,
            color = valueColor,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
private fun DashboardSliderRow(
    title: String,
    valueLabel: String,
    value: Float,
    range: ClosedFloatingPointRange<Float>,
    onChange: (Float) -> Unit
) {
    Column {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(title, style = MaterialTheme.typography.bodyMedium, color = StarlightWhite)
            Text(valueLabel, style = MaterialTheme.typography.labelMedium, color = NeonCyan)
        }
        Slider(
            value = value.coerceIn(range.start, range.endInclusive),
            onValueChange = onChange,
            valueRange = range,
            colors = SliderDefaults.colors(
                thumbColor = NeonCyan,
                activeTrackColor = ElectricBlue,
                inactiveTrackColor = ObsidianVoid
            )
        )
    }
}

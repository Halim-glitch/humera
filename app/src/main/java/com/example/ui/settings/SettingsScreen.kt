package com.example.ui.settings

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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Memory
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.example.ai.gemini.GeminiCatalogueSnapshot
import com.example.ai.gemini.GeminiRuntimeTelemetry
import com.example.ai.provider.AiProviderType
import com.example.core.database.ApiKeyEntity
import com.example.core.database.MemoryItemEntity
import com.example.domain.models.AssistantState
import com.example.domain.models.DeviceTelemetry
import com.example.domain.models.HumeraSettings
import com.example.domain.models.PermissionStatus
import com.example.domain.models.PermissionStatusItem
import com.example.ui.components.HumeraGlassCard
import com.example.ui.components.HumeraHolographicCore
import com.example.ui.theme.AlertCrimson
import com.example.ui.theme.AmberWarning
import com.example.ui.theme.DeepGlassSurface
import com.example.ui.theme.ElectricBlue
import com.example.ui.theme.GlassBorderSubtle
import com.example.ui.theme.HoloMint
import com.example.ui.theme.MutedSlate
import com.example.ui.theme.NeonCyan
import com.example.ui.theme.ObsidianVoid
import com.example.ui.theme.PlasmaViolet
import com.example.ui.theme.SolarGold
import com.example.ui.theme.StarlightWhite
import com.example.voice.audio.WakeWordEngine

@Composable
fun SettingsScreen(
    settings: HumeraSettings,
    telemetry: DeviceTelemetry,
    permissions: List<PermissionStatusItem>,
    memories: List<MemoryItemEntity>,
    apiKeys: List<ApiKeyEntity>,
    totalTokensUsed: Long,
    validatingKeyId: Long?,
    keyValidationBanner: String?,
    isAccessibilityConnected: Boolean,
    isForegroundServiceRunning: Boolean,
    isWakeStandbyActive: Boolean = false,
    wakeStatusMessage: String = "",
    enrolledWakeTemplateCount: Int = 0,
    isEnrollingWakeWord: Boolean = false,
    wakeEnrollmentBanner: String? = null,
    exportedDataJson: String? = null,
    geminiCatalogue: GeminiCatalogueSnapshot = GeminiCatalogueSnapshot(),
    geminiTelemetry: GeminiRuntimeTelemetry = GeminiRuntimeTelemetry(),
    isTestingModel: Boolean = false,
    modelTestBanner: String? = null,
    onUpdateSettings: ((HumeraSettings) -> HumeraSettings) -> Unit,
    onToggleFloatingBubble: (Boolean) -> Unit,
    onToggleVoiceActivation: (Boolean) -> Unit = {},
    onEnrollWakeWordSample: () -> Unit = {},
    onClearWakeTemplates: () -> Unit = {},
    onAddApiKey: (AiProviderType, String, String, String) -> Unit = { _, _, _, _ -> },
    onDeleteApiKey: (Long) -> Unit = {},
    onSetApiKeyEnabled: (Long, Boolean) -> Unit = { _, _ -> },
    onValidateApiKey: (Long) -> Unit = {},
    onResetApiKeyHealth: (Long) -> Unit = {},
    onRefreshGeminiModels: () -> Unit = {},
    onTestGeminiModel: (String) -> Unit = {},
    onResetGeminiModelHealth: () -> Unit = {},
    onPermissionAction: (String) -> Unit,
    onAddMemory: (String, String, String) -> Boolean,
    onDeleteMemory: (Long) -> Unit,
    onClearConversations: () -> Unit,
    onSetRetentionDays: (Int) -> Unit = {},
    onExportData: () -> Unit = {},
    onDismissExport: () -> Unit = {},
    onClearAllLocalData: () -> Unit = {}
) {
    var previewState by remember { mutableStateOf(AssistantState.IDLE) }
    var newMemKey by remember { mutableStateOf("") }
    var newMemVal by remember { mutableStateOf("") }
    var preferredNameDraft by remember(settings.preferredUserName) { mutableStateOf(settings.preferredUserName) }
    var showClearHistoryConfirm by remember { mutableStateOf(false) }

    val responseLengths = listOf("Concise", "Balanced", "Detailed")
    val wakePhrases = WakeWordEngine.SUPPORTED_WAKE_PHRASES
    val languages = listOf("Auto", "English", "Hindi", "Bengali")
    val nowMs = System.currentTimeMillis()
    val healthyKeyCount = apiKeys.count {
        it.provider.equals(settings.selectedProvider, ignoreCase = true) &&
            it.isEnabled && !it.isQuotaExhausted && it.cooldownUntilMs <= nowMs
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
                Text("SYSTEM SETTINGS", style = MaterialTheme.typography.headlineMedium, color = StarlightWhite)
                Spacer(Modifier.height(4.dp))
                Text(
                    text = "Configure AI Providers, Keystore API Vault, Offline Wake-Word, Floating Orb, Permissions & Privacy.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        // DEDICATED AI PROVIDER & MULTI-API-KEY VAULT
        item {
            ApiKeyManagerSection(
                settings = settings,
                apiKeys = apiKeys,
                totalTokensUsed = totalTokensUsed,
                validatingKeyId = validatingKeyId,
                keyValidationBanner = keyValidationBanner,
                discoveredGeminiModels = geminiCatalogue.discoveredModels.map { it.modelId },
                onUpdateSettings = onUpdateSettings,
                onAddApiKey = onAddApiKey,
                onDeleteApiKey = onDeleteApiKey,
                onSetApiKeyEnabled = onSetApiKeyEnabled,
                onValidateApiKey = onValidateApiKey,
                onResetApiKeyHealth = onResetApiKeyHealth
            )
        }

        // GEMINI MODEL MANAGEMENT & AUTOMATIC FAILOVER DASHBOARD
        if (AiProviderType.fromId(settings.selectedProvider) == AiProviderType.GEMINI) {
            item {
                GeminiModelDashboardSection(
                    settings = settings,
                    catalogue = geminiCatalogue,
                    telemetry = geminiTelemetry,
                    isTestingModel = isTestingModel,
                    modelTestBanner = modelTestBanner,
                    onUpdateSettings = onUpdateSettings,
                    onRefreshModels = onRefreshGeminiModels,
                    onTestSelectedModel = onTestGeminiModel,
                    onResetModelHealth = onResetGeminiModelHealth
                )
            }
        }

        // AI RESPONSE TUNING
        item {
            HumeraGlassCard {
                Text("AI RESPONSE PARAMETERS", style = MaterialTheme.typography.labelLarge, color = NeonCyan)
                Spacer(Modifier.height(8.dp))
                Text("RESPONSE LENGTH", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Spacer(Modifier.height(6.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    responseLengths.forEach { len ->
                        SelectablePill(
                            label = len,
                            selected = settings.responseLength == len,
                            onClick = { onUpdateSettings { it.copy(responseLength = len) } }
                        )
                    }
                }
                Spacer(Modifier.height(10.dp))
                LabeledSlider(
                    title = "Temperature (Creativity)",
                    valueText = String.format("%.2f", settings.creativity),
                    value = settings.creativity,
                    range = 0.1f..1.0f,
                    onChange = { v -> onUpdateSettings { it.copy(creativity = v) } }
                )
                LabeledSlider(
                    title = "Max Output Tokens",
                    valueText = "${settings.maxOutputTokens}",
                    value = settings.maxOutputTokens.toFloat(),
                    range = 256f..4096f,
                    onChange = { v -> onUpdateSettings { it.copy(maxOutputTokens = ((v.toInt() / 128) * 128).coerceAtLeast(256)) } }
                )
                SettingToggleRow(
                    title = "Conversation Memory",
                    subtitle = "Include approved memory context in AI replies",
                    checked = settings.memoryEnabled,
                    onCheckedChange = { c -> onUpdateSettings { it.copy(memoryEnabled = c) } }
                )
                Spacer(Modifier.height(6.dp))
                OutlinedButton(
                    onClick = { showClearHistoryConfirm = true },
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = AlertCrimson),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("Clear Conversation History")
                }
            }
        }

        // VOICE, OFFLINE DSP WAKE-WORD & CONTINUOUS CONVERSATION
        item {
            HumeraGlassCard {
                Text("VOICE & OFFLINE WAKE-WORD DSP", style = MaterialTheme.typography.labelLarge, color = NeonCyan)
                Spacer(Modifier.height(6.dp))
                SettingToggleRow(
                    title = "Foreground Offline Wake-Word Standby",
                    subtitle = if (isWakeStandbyActive) {
                        "100% local AudioRecord DSP listening for \"${settings.wakePhrase}\" ($wakeStatusMessage)"
                    } else {
                        "Runs locally on-device with a visible microphone notification. Stops when force-stopped by Android."
                    },
                    checked = settings.voiceActivationEnabled,
                    onCheckedChange = onToggleVoiceActivation
                )

                Spacer(Modifier.height(8.dp))
                Text("WAKE PHRASE", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Spacer(Modifier.height(6.dp))
                Row(
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    wakePhrases.forEach { phrase ->
                        SelectablePill(
                            label = phrase,
                            selected = settings.wakePhrase == phrase,
                            onClick = { onUpdateSettings { it.copy(wakePhrase = phrase) } }
                        )
                    }
                }

                Spacer(Modifier.height(10.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Button(
                        onClick = onEnrollWakeWordSample,
                        enabled = !isEnrollingWakeWord,
                        colors = ButtonDefaults.buttonColors(containerColor = HoloMint, contentColor = ObsidianVoid),
                        modifier = Modifier.weight(1f).testTag("enroll_wake_word_button")
                    ) {
                        if (isEnrollingWakeWord) {
                            CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp, color = ObsidianVoid)
                            Spacer(Modifier.width(6.dp))
                            Text("Recording 1.6s...")
                        } else {
                            Icon(Icons.Default.Mic, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("Enroll Voice Sample ($enrolledWakeTemplateCount)")
                        }
                    }
                    if (enrolledWakeTemplateCount > 0) {
                        OutlinedButton(
                            onClick = onClearWakeTemplates,
                            colors = ButtonDefaults.outlinedButtonColors(contentColor = AlertCrimson)
                        ) {
                            Text("Clear")
                        }
                    }
                }
                if (!wakeEnrollmentBanner.isNullOrBlank()) {
                    Spacer(Modifier.height(6.dp))
                    Text(
                        text = wakeEnrollmentBanner,
                        style = MaterialTheme.typography.bodySmall,
                        color = SolarGold
                    )
                }

                Spacer(Modifier.height(10.dp))
                Text("ASSISTANT LANGUAGE", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Spacer(Modifier.height(6.dp))
                Row(
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    languages.forEach { lang ->
                        SelectablePill(
                            label = lang,
                            selected = settings.assistantLanguage == lang,
                            onClick = { onUpdateSettings { it.copy(assistantLanguage = lang) } }
                        )
                    }
                }
                Spacer(Modifier.height(10.dp))
                LabeledSlider(
                    title = "Offline Wake Sensitivity",
                    valueText = "${(settings.wakeSensitivity * 100).toInt()}%",
                    value = settings.wakeSensitivity,
                    range = 0.3f..1.0f,
                    onChange = { v -> onUpdateSettings { it.copy(wakeSensitivity = v) } }
                )
                LabeledSlider(
                    title = "Speaking Speed",
                    valueText = String.format("%.2fx", settings.speakingSpeed),
                    value = settings.speakingSpeed,
                    range = 0.7f..1.6f,
                    onChange = { v -> onUpdateSettings { it.copy(speakingSpeed = v) } }
                )
                LabeledSlider(
                    title = "Speaking Volume",
                    valueText = "${(settings.speakingVolume * 100).toInt()}%",
                    value = settings.speakingVolume,
                    range = 0.2f..1.0f,
                    onChange = { v -> onUpdateSettings { it.copy(speakingVolume = v) } }
                )
                SettingToggleRow(
                    title = "Continuous Hands-Free Conversation",
                    subtitle = "Automatically resume listening right after Humera finishes speaking",
                    checked = settings.continuousConversationEnabled,
                    onCheckedChange = { c -> onUpdateSettings { it.copy(continuousConversationEnabled = c) } }
                )
                SettingToggleRow(
                    title = "Instant Barge-In Interrupt",
                    subtitle = "Stop TTS immediately when you tap the core or issue a new command",
                    checked = settings.interruptModeEnabled,
                    onCheckedChange = { c -> onUpdateSettings { it.copy(interruptModeEnabled = c) } }
                )
                SettingToggleRow(
                    title = "Noise Filtering",
                    subtitle = "Reduce ambient false triggers during active listening",
                    checked = settings.noiseSuppressionEnabled,
                    onCheckedChange = { c -> onUpdateSettings { it.copy(noiseSuppressionEnabled = c) } }
                )
            }
        }

        // FLOATING ORB SETTINGS + INTERACTIVE STATE PREVIEW
        item {
            HumeraGlassCard {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("FLOATING HUMERA ORB", style = MaterialTheme.typography.labelLarge, color = NeonCyan)
                        Text(
                            text = if (isForegroundServiceRunning) "Foreground overlay service active"
                            else "Requires Display Over Other Apps permission",
                            style = MaterialTheme.typography.labelSmall,
                            color = if (isForegroundServiceRunning) HoloMint else MutedSlate
                        )
                    }
                    Switch(
                        checked = settings.floatingBubbleEnabled,
                        onCheckedChange = onToggleFloatingBubble,
                        colors = SwitchDefaults.colors(checkedThumbColor = ObsidianVoid, checkedTrackColor = NeonCyan),
                        modifier = Modifier.testTag("toggle_floating_bubble")
                    )
                }

                Spacer(Modifier.height(12.dp))
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(16.dp))
                        .background(ObsidianVoid.copy(alpha = 0.85f))
                        .border(1.dp, GlassBorderSubtle, RoundedCornerShape(16.dp))
                        .padding(vertical = 14.dp),
                    contentAlignment = Alignment.Center
                ) {
                    HumeraHolographicCore(
                        state = previewState,
                        audioLevel = if (previewState == AssistantState.LISTENING) 0.72f else 0.2f,
                        executionProgress = 0.65f,
                        animationSpeed = settings.animationSpeed,
                        idleAnimationEnabled = settings.idleAnimationEnabled,
                        size = (settings.bubbleSizeDp * 1.65f).dp,
                        onClick = {
                            val states = AssistantState.entries
                            previewState = states[(states.indexOf(previewState) + 1) % states.size]
                        },
                        modifier = Modifier.alpha(settings.bubbleAlpha)
                    )
                }

                Spacer(Modifier.height(8.dp))
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    AssistantState.entries.forEach { st ->
                        SelectablePill(
                            label = st.name,
                            selected = previewState == st,
                            onClick = { previewState = st }
                        )
                    }
                }

                Spacer(Modifier.height(10.dp))
                LabeledSlider(
                    title = "Orb Size",
                    valueText = "${settings.bubbleSizeDp.toInt()} dp",
                    value = settings.bubbleSizeDp,
                    range = 48f..88f,
                    onChange = { v -> onUpdateSettings { it.copy(bubbleSizeDp = v) } }
                )
                LabeledSlider(
                    title = "Transparency",
                    valueText = "${(settings.bubbleAlpha * 100).toInt()}%",
                    value = settings.bubbleAlpha,
                    range = 0.45f..1.0f,
                    onChange = { v -> onUpdateSettings { it.copy(bubbleAlpha = v) } }
                )
                LabeledSlider(
                    title = "Animation Speed",
                    valueText = String.format("%.1fx", settings.animationSpeed),
                    value = settings.animationSpeed,
                    range = 0.5f..1.8f,
                    onChange = { v -> onUpdateSettings { it.copy(animationSpeed = v) } }
                )
                SettingToggleRow(
                    title = "Magnetic Edge Snapping",
                    subtitle = "Automatically snaps dragged orb to nearest screen edge",
                    checked = settings.edgeSnappingEnabled,
                    onCheckedChange = { c -> onUpdateSettings { it.copy(edgeSnappingEnabled = c) } }
                )
                SettingToggleRow(
                    title = "Idle Breathing Animation",
                    subtitle = "Subtle battery-efficient idle pulse",
                    checked = settings.idleAnimationEnabled,
                    onCheckedChange = { c -> onUpdateSettings { it.copy(idleAnimationEnabled = c) } }
                )
            }
        }

        // DEVICE PERMISSIONS CENTER
        item {
            HumeraGlassCard {
                Text("DEVICE PERMISSIONS", style = MaterialTheme.typography.labelLarge, color = NeonCyan)
                Spacer(Modifier.height(8.dp))
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    permissions.forEach { perm ->
                        val (statusColor, statusLabel) = when (perm.status) {
                            PermissionStatus.GRANTED -> HoloMint to "GRANTED"
                            PermissionStatus.NOT_GRANTED -> AlertCrimson to "NOT GRANTED"
                            PermissionStatus.NEEDS_SETUP -> AmberWarning to "NEEDS SETUP"
                            PermissionStatus.RESTRICTED -> PlasmaViolet to "RESTRICTED"
                        }
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(14.dp))
                                .background(ObsidianVoid.copy(alpha = 0.72f))
                                .border(1.dp, GlassBorderSubtle, RoundedCornerShape(14.dp))
                                .padding(12.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text(perm.title, style = MaterialTheme.typography.titleMedium, color = StarlightWhite)
                                    Spacer(Modifier.width(8.dp))
                                    Text(statusLabel, style = MaterialTheme.typography.labelSmall, color = statusColor)
                                }
                                Spacer(Modifier.height(2.dp))
                                Text(perm.description, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            Spacer(Modifier.width(8.dp))
                            OutlinedButton(
                                onClick = { onPermissionAction(perm.id) },
                                modifier = Modifier.testTag("perm_action_${perm.id}")
                            ) {
                                Text(perm.actionLabel, style = MaterialTheme.typography.labelSmall)
                            }
                        }
                    }
                }
            }
        }

        // AUTOMATION SETTINGS
        item {
            HumeraGlassCard {
                Text("AUTOMATION ENGINE", style = MaterialTheme.typography.labelLarge, color = NeonCyan)
                Spacer(Modifier.height(8.dp))
                LabeledSlider(
                    title = "Max Actions per Command",
                    valueText = "${settings.maxTaskCount} tasks",
                    value = settings.maxTaskCount.toFloat(),
                    range = 1f..10f,
                    onChange = { v -> onUpdateSettings { it.copy(maxTaskCount = v.toInt()) } }
                )
                LabeledSlider(
                    title = "Max Concurrent Independent Tasks",
                    valueText = "${settings.maxConcurrentApiRequests}",
                    value = settings.maxConcurrentApiRequests.toFloat(),
                    range = 1f..4f,
                    onChange = { v -> onUpdateSettings { it.copy(maxConcurrentApiRequests = v.toInt()) } }
                )
                LabeledSlider(
                    title = "Action Timeout",
                    valueText = "${settings.actionTimeoutSeconds}s",
                    value = settings.actionTimeoutSeconds.toFloat(),
                    range = 5f..45f,
                    onChange = { v -> onUpdateSettings { it.copy(actionTimeoutSeconds = v.toInt()) } }
                )
                SettingToggleRow(
                    title = "Confirm Sensitive Actions",
                    subtitle = "Always ask before sending drafts, dialing calls, following/deleting, or high-risk steps",
                    checked = settings.confirmSensitiveActions,
                    onCheckedChange = { c -> onUpdateSettings { it.copy(confirmSensitiveActions = c) } }
                )
            }
        }

        // MEMORY & PERSONALIZATION MANAGER
        item {
            HumeraGlassCard {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Default.Memory, contentDescription = null, tint = NeonCyan)
                    Spacer(Modifier.width(8.dp))
                    Text("MEMORY & PERSONALIZATION", style = MaterialTheme.typography.labelLarge, color = NeonCyan)
                }
                Spacer(Modifier.height(8.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedTextField(
                        value = preferredNameDraft,
                        onValueChange = { preferredNameDraft = it },
                        label = { Text("Preferred Name") },
                        singleLine = true,
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedBorderColor = NeonCyan,
                            unfocusedBorderColor = GlassBorderSubtle,
                            focusedTextColor = StarlightWhite,
                            unfocusedTextColor = StarlightWhite
                        ),
                        modifier = Modifier.weight(1f)
                    )
                    Button(
                        onClick = {
                            onUpdateSettings { it.copy(preferredUserName = preferredNameDraft.trim()) }
                        }
                    ) {
                        Text("Save")
                    }
                }
                Spacer(Modifier.height(10.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    OutlinedTextField(
                        value = newMemKey,
                        onValueChange = { newMemKey = it },
                        placeholder = { Text("Topic (e.g. City)") },
                        singleLine = true,
                        modifier = Modifier.weight(1f).testTag("memory_key_input")
                    )
                    OutlinedTextField(
                        value = newMemVal,
                        onValueChange = { newMemVal = it },
                        placeholder = { Text("Value (e.g. Kolkata)") },
                        singleLine = true,
                        modifier = Modifier.weight(1f).testTag("memory_value_input")
                    )
                    IconButton(
                        onClick = {
                            if (onAddMemory("preference", newMemKey, newMemVal)) {
                                newMemKey = ""
                                newMemVal = ""
                            }
                        },
                        modifier = Modifier
                            .size(48.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .background(NeonCyan)
                            .testTag("add_memory_button")
                    ) {
                        Icon(Icons.Default.Add, contentDescription = "Add memory", tint = ObsidianVoid)
                    }
                }
                Spacer(Modifier.height(8.dp))
                if (memories.isEmpty()) {
                    Text(
                        text = "No custom memory facts saved yet. Passwords, PINs, OTPs, and API keys are automatically blocked.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                } else {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        memories.forEach { item ->
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(12.dp))
                                    .background(ObsidianVoid.copy(alpha = 0.72f))
                                    .padding(horizontal = 12.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(item.keyLabel, style = MaterialTheme.typography.labelMedium, color = NeonCyan)
                                    Text(item.valueText, style = MaterialTheme.typography.bodyMedium, color = StarlightWhite)
                                }
                                IconButton(onClick = { onDeleteMemory(item.id) }) {
                                    Icon(Icons.Default.Delete, contentDescription = "Delete memory", tint = AlertCrimson)
                                }
                            }
                        }
                    }
                }
            }
        }

        // PRIVACY & LOCK-SCREEN TRANSPARENCY
        item {
            HumeraGlassCard(borderColor = PlasmaViolet.copy(alpha = 0.6f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Default.Shield, contentDescription = null, tint = PlasmaViolet)
                    Spacer(Modifier.width(8.dp))
                    Text("PRIVACY & LOCK-SCREEN POLICY", style = MaterialTheme.typography.labelLarge, color = PlasmaViolet)
                }
                Spacer(Modifier.height(6.dp))
                SettingToggleRow(
                    title = "Local-Only / Offline Mode",
                    subtitle = "Disables cloud AI requests; keeps offline device controls active",
                    checked = settings.localOnlyMode,
                    onCheckedChange = { c -> onUpdateSettings { it.copy(localOnlyMode = c) } }
                )
                SettingToggleRow(
                    title = "Allow Microphone Input",
                    subtitle = "Master privacy switch for Humera voice capture",
                    checked = settings.microphoneAllowed,
                    onCheckedChange = { c -> onUpdateSettings { it.copy(microphoneAllowed = c) } }
                )
                SettingToggleRow(
                    title = "Allow Camera AI",
                    subtitle = "Master privacy switch for CameraX visual Q&A",
                    checked = settings.cameraAllowed,
                    onCheckedChange = { c -> onUpdateSettings { it.copy(cameraAllowed = c) } }
                )
                Spacer(Modifier.height(8.dp))
                Row(verticalAlignment = Alignment.Top) {
                    Icon(Icons.Default.Lock, contentDescription = null, tint = NeonCyan, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = "Lock-Screen & Android Limits: Humera never bypasses PIN/biometric locks, never reads password fields or banking OTPs, excludes local databases and Keystore credentials from Android cloud backups, and cannot listen silently after being force-stopped by Android.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }

        // DIAGNOSTICS, DATA EXPORT, FULL WIPE & ABOUT
        item {
            DiagnosticsAboutSection(
                settings = settings,
                telemetry = telemetry,
                healthyKeyCount = healthyKeyCount,
                totalKeyCount = apiKeys.size,
                totalTokensUsed = totalTokensUsed,
                enrolledWakeTemplateCount = enrolledWakeTemplateCount,
                isAccessibilityConnected = isAccessibilityConnected,
                isForegroundServiceRunning = isForegroundServiceRunning,
                isWakeStandbyActive = isWakeStandbyActive,
                exportedDataJson = exportedDataJson,
                onSetRetentionDays = onSetRetentionDays,
                onExportData = onExportData,
                onDismissExport = onDismissExport,
                onClearAllLocalData = onClearAllLocalData
            )
        }
    }

    if (showClearHistoryConfirm) {
        AlertDialog(
            onDismissRequest = { showClearHistoryConfirm = false },
            containerColor = DeepGlassSurface,
            titleContentColor = StarlightWhite,
            textContentColor = MaterialTheme.colorScheme.onSurfaceVariant,
            title = { Text("Clear Conversation History?") },
            text = { Text("All locally saved Humera messages will be permanently removed.") },
            confirmButton = {
                Button(
                    onClick = {
                        showClearHistoryConfirm = false
                        onClearConversations()
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = AlertCrimson, contentColor = StarlightWhite)
                ) {
                    Text("Clear All")
                }
            },
            dismissButton = {
                TextButton(onClick = { showClearHistoryConfirm = false }) { Text("Cancel") }
            }
        )
    }
}

@Composable
private fun SelectablePill(
    label: String,
    selected: Boolean,
    onClick: () -> Unit
) {
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(50))
            .background(if (selected) NeonCyan.copy(alpha = 0.22f) else ObsidianVoid.copy(alpha = 0.8f))
            .border(1.dp, if (selected) NeonCyan else GlassBorderSubtle, RoundedCornerShape(50))
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 7.dp)
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = if (selected) NeonCyan else StarlightWhite
        )
    }
}

@Composable
private fun LabeledSlider(
    title: String,
    valueText: String,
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
            Text(valueText, style = MaterialTheme.typography.labelMedium, color = NeonCyan)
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

@Composable
private fun SettingToggleRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium, color = StarlightWhite)
            Text(subtitle, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            colors = SwitchDefaults.colors(checkedThumbColor = ObsidianVoid, checkedTrackColor = NeonCyan)
        )
    }
}

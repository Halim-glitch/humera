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
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Key
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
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
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import com.example.ai.gemini.HumeraModelConfig
import com.example.ai.prompts.HumeraSystemPrompts
import com.example.ai.provider.AiProviderType
import com.example.core.database.ApiKeyEntity
import com.example.data.security.AndroidKeyStoreCipher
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
import com.example.ui.theme.WarmGoldBorder

@Composable
fun ApiKeyManagerSection(
    settings: HumeraSettings,
    apiKeys: List<ApiKeyEntity>,
    totalTokensUsed: Long,
    validatingKeyId: Long?,
    keyValidationBanner: String?,
    discoveredGeminiModels: List<String> = emptyList(),
    onUpdateSettings: ((HumeraSettings) -> HumeraSettings) -> Unit,
    onAddApiKey: (AiProviderType, String, String, String) -> Unit,
    onDeleteApiKey: (Long) -> Unit,
    onSetApiKeyEnabled: (Long, Boolean) -> Unit,
    onValidateApiKey: (Long) -> Unit,
    onResetApiKeyHealth: (Long) -> Unit
) {
    val activeProvider = AiProviderType.fromId(settings.selectedProvider)
    val suggestedModels = remember(activeProvider, discoveredGeminiModels) {
        if (activeProvider == AiProviderType.GEMINI && discoveredGeminiModels.isNotEmpty()) {
            (discoveredGeminiModels + HumeraModelConfig.modelsForProvider(activeProvider)).distinct()
        } else {
            HumeraModelConfig.modelsForProvider(activeProvider)
        }
    }

    var newKeyLabel by remember { mutableStateOf("") }
    var newKeySecret by remember { mutableStateOf("") }
    var showRawSecret by remember { mutableStateOf(false) }
    var keySpecificBaseUrl by remember { mutableStateOf("") }
    var customModelDraft by remember(settings.selectedModel) { mutableStateOf(settings.selectedModel) }
    var customBaseUrlDraft by remember(settings.customProviderBaseUrl) { mutableStateOf(settings.customProviderBaseUrl) }
    var customSystemPromptDraft by remember(settings.customSystemPrompt) { mutableStateOf(settings.customSystemPrompt) }

    val providerKeys = remember(apiKeys, activeProvider) {
        apiKeys.filter { it.provider.equals(activeProvider.id, ignoreCase = true) }
    }
    val nowMs = System.currentTimeMillis()
    val healthyCount = providerKeys.count { it.isEnabled && !it.isQuotaExhausted && it.cooldownUntilMs <= nowMs }

    HumeraGlassCard(borderColor = WarmGoldBorder) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Default.Key, contentDescription = null, tint = SolarGold)
                Spacer(Modifier.width(8.dp))
                Text(
                    text = "AI ENGINE & MULTI-KEY VAULT",
                    style = MaterialTheme.typography.labelLarge,
                    color = SolarGold
                )
            }
            Text(
                text = "$healthyCount/${providerKeys.size} READY",
                style = MaterialTheme.typography.labelSmall,
                color = if (healthyCount > 0) HoloMint else AmberWarning
            )
        }

        Spacer(Modifier.height(6.dp))
        Text(
            text = "Direct HTTPS REST (Zero Firebase). Keys are encrypted on-device with Android Keystore AES-256-GCM and automatically rotated on quota or rate limits.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )

        Spacer(Modifier.height(10.dp))
        Text("AI PROVIDER", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.height(6.dp))
        Row(
            modifier = Modifier.horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            AiProviderType.entries.forEach { provider ->
                val selected = activeProvider == provider
                KeySectionPill(
                    label = provider.displayName,
                    selected = selected,
                    accent = if (provider == AiProviderType.GEMINI) SolarGold else NeonCyan,
                    onClick = {
                        onUpdateSettings {
                            it.copy(
                                selectedProvider = provider.id,
                                selectedModel = provider.defaultModel
                            )
                        }
                    },
                    modifier = Modifier.testTag("provider_pill_${provider.id.lowercase()}")
                )
            }
        }

        Spacer(Modifier.height(10.dp))
        Text("MODEL SELECTION", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.height(6.dp))
        Row(
            modifier = Modifier.horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            suggestedModels.forEach { model ->
                KeySectionPill(
                    label = model,
                    selected = settings.selectedModel == model,
                    accent = NeonCyan,
                    onClick = {
                        customModelDraft = model
                        onUpdateSettings { it.copy(selectedModel = model) }
                    }
                )
            }
        }

        Spacer(Modifier.height(8.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            OutlinedTextField(
                value = customModelDraft,
                onValueChange = { customModelDraft = it },
                label = { Text("Custom Model ID") },
                singleLine = true,
                colors = OutlinedTextFieldDefaults.colors(
                    focusedBorderColor = NeonCyan,
                    unfocusedBorderColor = GlassBorderSubtle,
                    focusedTextColor = StarlightWhite,
                    unfocusedTextColor = StarlightWhite
                ),
                modifier = Modifier.weight(1f).testTag("custom_model_input")
            )
            Button(
                onClick = {
                    val trimmed = customModelDraft.trim()
                    if (trimmed.isNotEmpty()) {
                        onUpdateSettings { it.copy(selectedModel = trimmed) }
                    }
                }
            ) {
                Text("Apply")
            }
        }

        if (activeProvider == AiProviderType.OPENAI_COMPATIBLE) {
            Spacer(Modifier.height(8.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                OutlinedTextField(
                    value = customBaseUrlDraft,
                    onValueChange = { customBaseUrlDraft = it },
                    label = { Text("HTTPS Endpoint / Backend Proxy URL") },
                    placeholder = { Text("https://api.openai.com/v1") },
                    singleLine = true,
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = SolarGold,
                        unfocusedBorderColor = GlassBorderSubtle,
                        focusedTextColor = StarlightWhite,
                        unfocusedTextColor = StarlightWhite
                    ),
                    modifier = Modifier.weight(1f).testTag("custom_base_url_input")
                )
                Button(
                    onClick = {
                        onUpdateSettings { it.copy(customProviderBaseUrl = customBaseUrlDraft.trim()) }
                    }
                ) {
                    Text("Save")
                }
            }
        }

        Spacer(Modifier.height(14.dp))
        Text(
            text = "ADD ${activeProvider.displayName.uppercase()} API KEY",
            style = MaterialTheme.typography.labelSmall,
            color = SolarGold
        )
        Spacer(Modifier.height(6.dp))

        OutlinedTextField(
            value = newKeyLabel,
            onValueChange = { newKeyLabel = it },
            label = { Text("Key Label (e.g. Primary Personal Key)") },
            singleLine = true,
            colors = OutlinedTextFieldDefaults.colors(
                focusedBorderColor = SolarGold,
                unfocusedBorderColor = GlassBorderSubtle,
                focusedTextColor = StarlightWhite,
                unfocusedTextColor = StarlightWhite
            ),
            modifier = Modifier.fillMaxWidth().testTag("api_key_label_input")
        )
        Spacer(Modifier.height(8.dp))
        OutlinedTextField(
            value = newKeySecret,
            onValueChange = { newKeySecret = it },
            label = { Text("Paste API Key") },
            singleLine = true,
            visualTransformation = if (showRawSecret) VisualTransformation.None else PasswordVisualTransformation(),
            trailingIcon = {
                IconButton(onClick = { showRawSecret = !showRawSecret }) {
                    Icon(
                        imageVector = if (showRawSecret) Icons.Default.VisibilityOff else Icons.Default.Visibility,
                        contentDescription = if (showRawSecret) "Hide API key" else "Show API key",
                        tint = NeonCyan
                    )
                }
            },
            colors = OutlinedTextFieldDefaults.colors(
                focusedBorderColor = SolarGold,
                unfocusedBorderColor = GlassBorderSubtle,
                focusedTextColor = StarlightWhite,
                unfocusedTextColor = StarlightWhite
            ),
            modifier = Modifier.fillMaxWidth().testTag("api_key_secret_input")
        )

        if (activeProvider == AiProviderType.OPENAI_COMPATIBLE) {
            Spacer(Modifier.height(8.dp))
            OutlinedTextField(
                value = keySpecificBaseUrl,
                onValueChange = { keySpecificBaseUrl = it },
                label = { Text("Optional Key-Specific HTTPS Base URL") },
                singleLine = true,
                colors = OutlinedTextFieldDefaults.colors(
                    focusedBorderColor = NeonCyan,
                    unfocusedBorderColor = GlassBorderSubtle,
                    focusedTextColor = StarlightWhite,
                    unfocusedTextColor = StarlightWhite
                ),
                modifier = Modifier.fillMaxWidth()
            )
        }

        Spacer(Modifier.height(8.dp))
        Button(
            onClick = {
                if (newKeySecret.isNotBlank()) {
                    onAddApiKey(activeProvider, newKeyLabel, newKeySecret, keySpecificBaseUrl)
                    newKeyLabel = ""
                    newKeySecret = ""
                    keySpecificBaseUrl = ""
                    showRawSecret = false
                }
            },
            colors = ButtonDefaults.buttonColors(containerColor = SolarGold, contentColor = ObsidianVoid),
            modifier = Modifier.fillMaxWidth().testTag("add_api_key_button")
        ) {
            Icon(Icons.Default.Add, contentDescription = null)
            Spacer(Modifier.width(6.dp))
            Text("Encrypt & Add Key to Vault")
        }

        if (!keyValidationBanner.isNullOrBlank()) {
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
                    text = keyValidationBanner,
                    style = MaterialTheme.typography.bodyMedium,
                    color = StarlightWhite
                )
            }
        }

        Spacer(Modifier.height(12.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = "STORED KEYS (${providerKeys.size})",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Text(
                text = "TOTAL TOKENS: $totalTokensUsed",
                style = MaterialTheme.typography.labelSmall,
                color = NeonCyan
            )
        }
        Spacer(Modifier.height(6.dp))

        if (providerKeys.isEmpty()) {
            Text(
                text = "No ${activeProvider.displayName} API keys added yet. Add 1 or more keys above for automatic failover and rotation.",
                style = MaterialTheme.typography.bodyMedium,
                color = AmberWarning
            )
        } else {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                providerKeys.forEach { key ->
                    val inCooldown = key.cooldownUntilMs > nowMs
                    val statusText = when {
                        !key.isEnabled -> "DISABLED"
                        key.isQuotaExhausted && inCooldown -> "QUOTA COOLDOWN"
                        inCooldown -> "RATE COOLDOWN"
                        key.isValidated -> "VALIDATED"
                        else -> "ACTIVE"
                    }
                    val statusColor = when {
                        !key.isEnabled -> MutedSlate
                        key.isQuotaExhausted && inCooldown -> AlertCrimson
                        inCooldown -> AmberWarning
                        key.isValidated -> HoloMint
                        else -> NeonCyan
                    }

                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(14.dp))
                            .background(ObsidianVoid.copy(alpha = 0.8f))
                            .border(1.dp, statusColor.copy(alpha = 0.45f), RoundedCornerShape(14.dp))
                            .padding(12.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text(key.label, style = MaterialTheme.typography.titleMedium, color = StarlightWhite)
                                    Spacer(Modifier.width(8.dp))
                                    Text(statusText, style = MaterialTheme.typography.labelSmall, color = statusColor)
                                }
                                Text(
                                    text = key.maskedKey,
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = NeonCyan
                                )
                            }
                            Switch(
                                checked = key.isEnabled,
                                onCheckedChange = { onSetApiKeyEnabled(key.id, it) },
                                colors = SwitchDefaults.colors(checkedThumbColor = ObsidianVoid, checkedTrackColor = HoloMint)
                            )
                        }

                        Spacer(Modifier.height(4.dp))
                        Text(
                            text = "Req: ${key.requestCount}  •  Tokens: ${key.totalTokensUsed}  •  Errors: ${key.errorCount}",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        if (key.lastError.isNotBlank()) {
                            Spacer(Modifier.height(4.dp))
                            Text(
                                text = key.lastError,
                                style = MaterialTheme.typography.labelSmall,
                                color = AlertCrimson
                            )
                        }

                        Spacer(Modifier.height(8.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            OutlinedButton(
                                onClick = { onValidateApiKey(key.id) },
                                enabled = validatingKeyId != key.id,
                                modifier = Modifier.weight(1f)
                            ) {
                                if (validatingKeyId == key.id) {
                                    CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp, color = NeonCyan)
                                } else {
                                    Icon(Icons.Default.CheckCircle, contentDescription = null, modifier = Modifier.size(16.dp))
                                    Spacer(Modifier.width(4.dp))
                                    Text("Validate", style = MaterialTheme.typography.labelSmall)
                                }
                            }
                            if (inCooldown || key.isQuotaExhausted || key.errorCount > 0) {
                                OutlinedButton(onClick = { onResetApiKeyHealth(key.id) }) {
                                    Icon(Icons.Default.Refresh, contentDescription = "Reset cooldown", modifier = Modifier.size(16.dp))
                                }
                            }
                            IconButton(onClick = { onDeleteApiKey(key.id) }) {
                                Icon(Icons.Default.Delete, contentDescription = "Delete API key", tint = AlertCrimson)
                            }
                        }
                    }
                }
            }
        }

        Spacer(Modifier.height(12.dp))
        Text("HUMERA PERSONALITY & PROMPT", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.height(6.dp))
        Row(
            modifier = Modifier.horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            HumeraSystemPrompts.PERSONALITY_PRESETS.forEach { preset ->
                KeySectionPill(
                    label = preset,
                    selected = settings.personalityPreset == preset,
                    accent = SolarGold,
                    onClick = { onUpdateSettings { it.copy(personalityPreset = preset) } }
                )
            }
        }
        if (settings.personalityPreset == "Custom") {
            Spacer(Modifier.height(8.dp))
            OutlinedTextField(
                value = customSystemPromptDraft,
                onValueChange = { customSystemPromptDraft = it },
                label = { Text("Custom System Instruction") },
                minLines = 2,
                maxLines = 4,
                colors = OutlinedTextFieldDefaults.colors(
                    focusedBorderColor = SolarGold,
                    unfocusedBorderColor = GlassBorderSubtle,
                    focusedTextColor = StarlightWhite,
                    unfocusedTextColor = StarlightWhite
                ),
                modifier = Modifier.fillMaxWidth()
            )
            Spacer(Modifier.height(6.dp))
            OutlinedButton(
                onClick = { onUpdateSettings { it.copy(customSystemPrompt = customSystemPromptDraft.trim()) } },
                modifier = Modifier.fillMaxWidth()
            ) {
                Text("Save Custom Personality Prompt")
            }
        }

        Spacer(Modifier.height(10.dp))
        Text(
            text = AndroidKeyStoreCipher.CLIENT_SECURITY_DISCLOSURE,
            style = MaterialTheme.typography.labelSmall,
            color = MutedSlate
        )
    }
}

@Composable
private fun KeySectionPill(
    label: String,
    selected: Boolean,
    accent: Color,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(50))
            .background(if (selected) accent.copy(alpha = 0.22f) else ObsidianVoid.copy(alpha = 0.8f))
            .border(1.dp, if (selected) accent else GlassBorderSubtle, RoundedCornerShape(50))
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 7.dp)
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = if (selected) accent else StarlightWhite
        )
    }
}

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
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.Cloud
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.GraphicEq
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.SwapHoriz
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
import androidx.compose.ui.unit.dp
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
import com.example.ui.theme.PlasmaViolet
import com.example.ui.theme.SolarGold
import com.example.ui.theme.StarlightWhite
import com.example.voice.tts.CloudTtsProxyState
import com.example.voice.tts.InstalledTtsEngineInfo
import com.example.voice.tts.TtsProviderType
import com.example.voice.tts.VoiceGender
import com.example.voice.tts.VoiceProfile
import com.example.voice.tts.VoiceQualityTier
import com.example.voice.tts.VoiceRuntimeStatus
import com.example.voice.tts.VoiceSampleTexts
import java.util.Locale

@Composable
fun VoiceStudioSection(
    settings: HumeraSettings,
    voiceStatus: VoiceRuntimeStatus,
    availableVoices: List<VoiceProfile>,
    installedEngines: List<InstalledTtsEngineInfo>,
    isRefreshingCloudVoices: Boolean,
    voiceStudioBanner: String?,
    onUpdateSettings: ((HumeraSettings) -> HumeraSettings) -> Unit,
    onRefreshCloudVoices: (proxyUrl: String, authToken: String) -> Unit,
    onPreviewVoice: (VoiceProfile?, String) -> Unit,
    onStopVoicePreview: () -> Unit,
    onOpenInstallTtsVoicePack: () -> Unit,
    onSwitchToLocalDeviceVoice: () -> Unit = {
        onUpdateSettings { it.copy(ttsProvider = TtsProviderType.LOCAL_DEVICE_VOICE.id, selectedVoiceId = "") }
    }
) {
    val activeProviderPref = TtsProviderType.fromId(settings.ttsProvider)
    val selectedGender = VoiceGender.fromId(settings.selectedVoiceGender)
    var proxyUrlDraft by remember(settings.cloudTtsProxyUrl) { mutableStateOf(settings.cloudTtsProxyUrl) }
    var proxyTokenDraft by remember(settings.cloudTtsAuthToken) { mutableStateOf(settings.cloudTtsAuthToken) }

    val matchingVoices = remember(availableVoices, settings.selectedVoiceLanguage, selectedGender, activeProviderPref) {
        val langPrefix = settings.selectedVoiceLanguage.substringBefore('-').lowercase(Locale.ROOT)
        availableVoices.filter { voice ->
            val providerMatch = voice.provider == activeProviderPref
            val langMatch = voice.localeTag.lowercase(Locale.ROOT).startsWith(langPrefix)
            providerMatch && langMatch
        }.sortedWith(
            compareByDescending<VoiceProfile> { it.gender == selectedGender }
                .thenByDescending { it.qualityTier.rank }
                .thenBy { it.displayName }
        )
    }

    val statusBadgeText = when {
        voiceStatus.isVerifiedActive && voiceStatus.activeProvider == TtsProviderType.PREMIUM_NEURAL_VOICE ->
            "Verified Active • Chirp 3 HD"
        voiceStatus.isVerifiedActive ->
            "Verified Active • Local TTS"
        voiceStatus.activeQualityTier == VoiceQualityTier.UNAVAILABLE || voiceStatus.offerLocalFallbackSwitch ->
            "Unavailable"
        else ->
            "${voiceStatus.activeQualityTier.label} (Unverified)"
    }
    val statusBadgeColor = when {
        voiceStatus.isVerifiedActive && voiceStatus.activeProvider == TtsProviderType.PREMIUM_NEURAL_VOICE -> HoloMint
        voiceStatus.isVerifiedActive -> NeonCyan
        voiceStatus.activeQualityTier == VoiceQualityTier.UNAVAILABLE || voiceStatus.offerLocalFallbackSwitch -> AlertCrimson
        else -> AmberWarning
    }

    HumeraGlassCard(
        borderColor = SolarGold.copy(alpha = 0.5f),
        modifier = Modifier.testTag("voice_studio_section")
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Default.GraphicEq, contentDescription = null, tint = SolarGold)
                Spacer(Modifier.width(8.dp))
                Text("VOICE STUDIO", style = MaterialTheme.typography.labelLarge, color = SolarGold)
            }
            Text(
                text = statusBadgeText,
                style = MaterialTheme.typography.labelSmall,
                color = statusBadgeColor
            )
        }

        Spacer(Modifier.height(6.dp))
        Text(
            text = "Current Provider: ${voiceStatus.activeProvider.displayName}",
            style = MaterialTheme.typography.bodySmall,
            color = NeonCyan
        )
        Text(
            text = "Selected Voice: ${voiceStatus.activeVoiceName} • ${voiceStatus.activeVoiceGender.displayName} • ${voiceStatus.activeLanguageTag}",
            style = MaterialTheme.typography.bodySmall,
            color = StarlightWhite
        )

        if (!voiceStatus.fallbackNotice.isNullOrBlank()) {
            Spacer(Modifier.height(6.dp))
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(10.dp))
                    .background(
                        if (voiceStatus.offerLocalFallbackSwitch) AlertCrimson.copy(alpha = 0.14f)
                        else AmberWarning.copy(alpha = 0.14f)
                    )
                    .border(
                        1.dp,
                        if (voiceStatus.offerLocalFallbackSwitch) AlertCrimson.copy(alpha = 0.55f)
                        else AmberWarning.copy(alpha = 0.45f),
                        RoundedCornerShape(10.dp)
                    )
                    .padding(10.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    text = voiceStatus.fallbackNotice,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (voiceStatus.offerLocalFallbackSwitch) AlertCrimson else AmberWarning
                )
                if (voiceStatus.offerLocalFallbackSwitch) {
                    Button(
                        onClick = onSwitchToLocalDeviceVoice,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = NeonCyan,
                            contentColor = ObsidianVoid
                        ),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("switch_to_local_voice_button")
                    ) {
                        Icon(Icons.Default.SwapHoriz, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Switch to Local Device Voice")
                    }
                }
            }
        }
        if (!voiceStudioBanner.isNullOrBlank()) {
            Spacer(Modifier.height(6.dp))
            Text(voiceStudioBanner, style = MaterialTheme.typography.bodySmall, color = NeonCyan)
        }

        // 1. Explicit Two-Mode Voice Provider Selection
        Spacer(Modifier.height(12.dp))
        Text("1. VOICE PROVIDER MODE", style = MaterialTheme.typography.labelSmall, color = MutedSlate)
        Spacer(Modifier.height(6.dp))
        Row(
            modifier = Modifier.horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            TtsProviderType.entries.forEach { provider ->
                StudioPill(
                    label = when (provider) {
                        TtsProviderType.PREMIUM_NEURAL_VOICE -> "Premium Neural (Chirp 3 HD)"
                        TtsProviderType.LOCAL_DEVICE_VOICE -> "Local Device Voice"
                    },
                    selected = activeProviderPref == provider,
                    accent = SolarGold,
                    onClick = { onUpdateSettings { it.copy(ttsProvider = provider.id, selectedVoiceId = "") } },
                    modifier = Modifier.testTag("voice_provider_${provider.id.lowercase(Locale.ROOT)}")
                )
            }
        }
        Spacer(Modifier.height(4.dp))
        Text(activeProviderPref.summary, style = MaterialTheme.typography.bodySmall, color = MutedSlate)

        // 2. Secure HTTPS Cloud Chirp 3 HD Backend Proxy Setup
        if (activeProviderPref == TtsProviderType.PREMIUM_NEURAL_VOICE) {
            Spacer(Modifier.height(10.dp))
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(ObsidianVoid.copy(alpha = 0.72f))
                    .border(1.dp, GlassBorderSubtle, RoundedCornerShape(12.dp))
                    .padding(10.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Default.Cloud, contentDescription = null, tint = NeonCyan, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("CHIRP 3 HD HTTPS PROXY", style = MaterialTheme.typography.labelSmall, color = NeonCyan)
                    }
                    Text(
                        text = voiceStatus.cloudProxyState.label,
                        style = MaterialTheme.typography.labelSmall,
                        color = when (voiceStatus.cloudProxyState) {
                            CloudTtsProxyState.READY -> HoloMint
                            CloudTtsProxyState.NOT_CONFIGURED -> MutedSlate
                            else -> AmberWarning
                        }
                    )
                }
                OutlinedTextField(
                    value = proxyUrlDraft,
                    onValueChange = { proxyUrlDraft = it },
                    label = { Text("HTTPS Backend Proxy URL") },
                    placeholder = { Text("https://your-tts-proxy.example.com") },
                    singleLine = true,
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = NeonCyan,
                        unfocusedBorderColor = GlassBorderSubtle,
                        focusedTextColor = StarlightWhite,
                        unfocusedTextColor = StarlightWhite
                    ),
                    modifier = Modifier.fillMaxWidth().testTag("cloud_tts_proxy_url_input")
                )
                OutlinedTextField(
                    value = proxyTokenDraft,
                    onValueChange = { proxyTokenDraft = it },
                    label = { Text("Optional Proxy Bearer Token") },
                    singleLine = true,
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = NeonCyan,
                        unfocusedBorderColor = GlassBorderSubtle,
                        focusedTextColor = StarlightWhite,
                        unfocusedTextColor = StarlightWhite
                    ),
                    modifier = Modifier.fillMaxWidth()
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                    Button(
                        onClick = {
                            val cleanUrl = proxyUrlDraft.trim()
                            val cleanTok = proxyTokenDraft.trim()
                            onUpdateSettings {
                                it.copy(cloudTtsProxyUrl = cleanUrl, cloudTtsAuthToken = cleanTok)
                            }
                            onRefreshCloudVoices(cleanUrl, cleanTok)
                        },
                        enabled = !isRefreshingCloudVoices,
                        colors = ButtonDefaults.buttonColors(containerColor = NeonCyan, contentColor = ObsidianVoid),
                        modifier = Modifier.weight(1f).testTag("voice_refresh_cloud_button")
                    ) {
                        if (isRefreshingCloudVoices) {
                            CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp, color = ObsidianVoid)
                            Spacer(Modifier.width(6.dp))
                            Text("Connecting...")
                        } else {
                            Icon(Icons.Default.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("Save & Load Chirp 3 HD Voices")
                        }
                    }
                }
                Text(
                    text = "Strict Premium Guarantee: Zero GCP credentials are bundled in this APK. Supports progressive streaming (/v1/tts/stream) and buffered synthesis (/v1/tts/synthesize) without silent fallback to local TTS.",
                    style = MaterialTheme.typography.labelSmall,
                    color = MutedSlate
                )
            }
        }

        // 3. Gender Selection (Default: Natural Female)
        Spacer(Modifier.height(12.dp))
        Text("2. FEMALE / MALE VOICE PREFERENCE", style = MaterialTheme.typography.labelSmall, color = MutedSlate)
        Spacer(Modifier.height(6.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf(VoiceGender.FEMALE, VoiceGender.MALE).forEach { gender ->
                StudioPill(
                    label = gender.displayName,
                    selected = selectedGender == gender,
                    accent = HoloMint,
                    onClick = { onUpdateSettings { it.copy(selectedVoiceGender = gender.id, selectedVoiceId = "") } },
                    modifier = Modifier.testTag("voice_gender_${gender.id.lowercase(Locale.ROOT)}")
                )
            }
        }

        // 4. Primary Language & Auto-Detection
        Spacer(Modifier.height(12.dp))
        Text("3. VOICE LANGUAGE (HI / BN / EN)", style = MaterialTheme.typography.labelSmall, color = MutedSlate)
        Spacer(Modifier.height(6.dp))
        Row(
            modifier = Modifier.horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            VoiceSampleTexts.supportedLanguages.forEach { (tag, label) ->
                StudioPill(
                    label = label,
                    selected = settings.selectedVoiceLanguage.equals(tag, ignoreCase = true),
                    accent = NeonCyan,
                    onClick = { onUpdateSettings { it.copy(selectedVoiceLanguage = tag) } },
                    modifier = Modifier.testTag("voice_lang_${tag.lowercase(Locale.ROOT)}")
                )
            }
        }
        Spacer(Modifier.height(8.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text("Auto-Detect Reply Language", style = MaterialTheme.typography.titleSmall, color = StarlightWhite)
                Text(
                    "Detects Hindi, Bengali, Hinglish, Banglish, and English before synthesis.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MutedSlate
                )
            }
            Switch(
                checked = settings.voiceAutoLanguageDetect,
                onCheckedChange = { c -> onUpdateSettings { it.copy(voiceAutoLanguageDetect = c) } },
                colors = SwitchDefaults.colors(checkedThumbColor = ObsidianVoid, checkedTrackColor = NeonCyan)
            )
        }

        // 5. Real Live Voice Catalogue Picker (honest metadata per voice)
        Spacer(Modifier.height(10.dp))
        Text(
            text = "4. DISCOVERED VOICES FOR ${settings.selectedVoiceLanguage} (${matchingVoices.size})",
            style = MaterialTheme.typography.labelSmall,
            color = MutedSlate
        )
        Spacer(Modifier.height(6.dp))
        if (matchingVoices.isEmpty()) {
            Text(
                text = if (activeProviderPref == TtsProviderType.PREMIUM_NEURAL_VOICE) {
                    "No Chirp 3 HD voices loaded for ${settings.selectedVoiceLanguage}. Configure your HTTPS proxy above and tap Save & Load."
                } else {
                    "No individual local voice profiles enumerated yet for ${settings.selectedVoiceLanguage}. Tap Install Local Voice Packs below."
                },
                style = MaterialTheme.typography.bodySmall,
                color = MutedSlate
            )
        } else {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                matchingVoices.take(8).forEach { voice ->
                    val isSelected = settings.selectedVoiceId == voice.id ||
                        (settings.selectedVoiceId.isBlank() && voiceStatus.activeVoiceId == voice.id)
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .background(if (isSelected) NeonCyan.copy(alpha = 0.14f) else ObsidianVoid.copy(alpha = 0.72f))
                            .border(
                                1.dp,
                                if (isSelected) NeonCyan else GlassBorderSubtle,
                                RoundedCornerShape(10.dp)
                            )
                            .clickable {
                                onUpdateSettings {
                                    it.copy(
                                        selectedVoiceId = voice.id,
                                        selectedVoiceGender = if (voice.gender == VoiceGender.UNKNOWN) it.selectedVoiceGender else voice.gender.id,
                                        selectedVoiceLanguage = voice.localeTag
                                    )
                                }
                            }
                            .padding(horizontal = 10.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(voice.displayName, style = MaterialTheme.typography.bodyMedium, color = StarlightWhite)
                            Text(
                                "ID: ${voice.id} • ${voice.localeTag}",
                                style = MaterialTheme.typography.labelSmall,
                                color = MutedSlate
                            )
                            Text(
                                "${voice.provider.id} • ${voice.qualityTier.label} • ${voice.gender.displayName} • ${if (voice.isNetworkRequired) "Network Required" else "On-Device"}",
                                style = MaterialTheme.typography.labelSmall,
                                color = if (isSelected) NeonCyan else MutedSlate
                            )
                        }
                        OutlinedButton(
                            onClick = { onPreviewVoice(voice, voice.localeTag) },
                            modifier = Modifier.testTag("preview_voice_item_${voice.id}")
                        ) {
                            Icon(Icons.Default.PlayArrow, contentDescription = "Preview ${voice.displayName}", modifier = Modifier.size(16.dp))
                        }
                    }
                }
            }
        }

        // 6. Voice Style & Capability-Aware Speed / Volume Controls
        Spacer(Modifier.height(12.dp))
        Text("5. SPEED & VOLUME CONTROLS", style = MaterialTheme.typography.labelSmall, color = MutedSlate)
        Spacer(Modifier.height(6.dp))
        Row(
            modifier = Modifier.horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            VoiceSampleTexts.voiceStyles.forEach { styleName ->
                StudioPill(
                    label = styleName,
                    selected = settings.voiceStyle == styleName,
                    accent = PlasmaViolet,
                    onClick = { onUpdateSettings { it.copy(voiceStyle = styleName) } }
                )
            }
        }

        Spacer(Modifier.height(10.dp))
        val rateSupported = voiceStatus.activeCapabilities.supportsSpeakingRate &&
            activeProviderPref != TtsProviderType.PREMIUM_NEURAL_VOICE
        Column {
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text(
                    text = if (rateSupported) "Speaking Speed" else "Speaking Speed (Disabled for Chirp 3 HD)",
                    style = MaterialTheme.typography.bodyMedium,
                    color = if (rateSupported) StarlightWhite else MutedSlate
                )
                Text(
                    text = if (rateSupported) String.format(Locale.US, "%.2fx", settings.speakingSpeed) else "Native",
                    style = MaterialTheme.typography.labelMedium,
                    color = if (rateSupported) NeonCyan else MutedSlate
                )
            }
            Slider(
                value = settings.speakingSpeed.coerceIn(0.7f, 1.5f),
                onValueChange = { v -> onUpdateSettings { it.copy(speakingSpeed = v) } },
                enabled = rateSupported,
                valueRange = 0.7f..1.5f,
                colors = SliderDefaults.colors(
                    thumbColor = NeonCyan,
                    activeTrackColor = ElectricBlue,
                    inactiveTrackColor = ObsidianVoid
                )
            )
            if (!rateSupported) {
                Text(
                    text = voiceStatus.activeCapabilities.capabilityNote.ifBlank {
                        "Chirp 3 HD uses native neural prosody; speaking-rate and pitch overrides are disabled."
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = SolarGold
                )
            }
        }

        Column {
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text("Voice Output Volume (App Gain)", style = MaterialTheme.typography.bodyMedium, color = StarlightWhite)
                Text("${(settings.speakingVolume * 100).toInt()}%", style = MaterialTheme.typography.labelMedium, color = NeonCyan)
            }
            Slider(
                value = settings.speakingVolume.coerceIn(0.2f, 1.0f),
                onValueChange = { v -> onUpdateSettings { it.copy(speakingVolume = v) } },
                valueRange = 0.2f..1.0f,
                colors = SliderDefaults.colors(
                    thumbColor = NeonCyan,
                    activeTrackColor = ElectricBlue,
                    inactiveTrackColor = ObsidianVoid
                )
            )
        }

        // 7. Real-Time Audio & Latency Diagnostics Panel
        Spacer(Modifier.height(10.dp))
        val metrics = voiceStatus.lastMetrics
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(10.dp))
                .background(ObsidianVoid.copy(alpha = 0.78f))
                .border(1.dp, GlassBorderSubtle, RoundedCornerShape(10.dp))
                .padding(10.dp)
                .testTag("voice_diagnostics_panel"),
            verticalArrangement = Arrangement.spacedBy(3.dp)
        ) {
            Text("REAL-TIME VOICE & AUDIO DIAGNOSTICS", style = MaterialTheme.typography.labelSmall, color = NeonCyan)
            VoiceDiagLine("Selected Voice", voiceStatus.activeVoiceId.ifBlank { voiceStatus.activeVoiceName })
            VoiceDiagLine("Actual Provider Used", metrics?.actualProviderUsed?.ifBlank { null } ?: voiceStatus.activeProvider.id)
            VoiceDiagLine("Network Status", if (voiceStatus.isOnline) "Online" else "Offline")
            VoiceDiagLine(
                "Output Format & Rate",
                metrics?.outputFormatLabel?.ifBlank { null }
                    ?: voiceStatus.outputFormatLabel.ifBlank { "Not started" }
            )
            VoiceDiagLine("Audio Route", metrics?.audioRouteLabel?.ifBlank { null } ?: voiceStatus.audioRouteLabel)
            VoiceDiagLine(
                "Volume & Track State",
                "App ${(settings.speakingVolume * 100).toInt()}% • Media ${
                    (metrics?.systemMediaVolumePercent ?: voiceStatus.systemMediaVolumePercent)?.let { "$it%" } ?: "N/A"
                } • ${voiceStatus.audioTrackStateLabel}"
            )
            VoiceDiagLine(
                "TTFA / First-Byte",
                "TTFA ${metrics?.timeToFirstAudioMs?.let { "${it}ms" } ?: "—"} • TTFB ${metrics?.ttsFirstByteLatencyMs?.let { "${it}ms" } ?: "—"}"
            )
            VoiceDiagLine(
                "Synthesis & Mode",
                "Total ${metrics?.totalSynthesisLatencyMs?.let { "${it}ms" } ?: "—"} • ${
                    when {
                        metrics == null -> "No turn yet"
                        metrics.streamingUsed -> "Progressive Stream"
                        else -> "Chunked Prefetch (${metrics.chunkCount} chunk(s))"
                    }
                }"
            )
            if (metrics?.inputRmsDbfs != null && metrics.outputRmsDbfs != null) {
                VoiceDiagLine(
                    "Signal Loudness",
                    String.format(
                        Locale.US,
                        "%.1f → %.1f dBFS (gain %+.1f dB, clip %.2f%%)",
                        metrics.inputRmsDbfs,
                        metrics.outputRmsDbfs,
                        metrics.appliedGainDb ?: 0f,
                        (metrics.clippingRatio ?: 0f) * 100f
                    )
                )
            }
            VoiceDiagLine(
                "Playback Result",
                when {
                    metrics == null -> "Run Test Voice to measure"
                    metrics.playbackSucceeded -> "Succeeded (${metrics.totalSpeechDurationMs?.let { "${it}ms" } ?: "done"})"
                    metrics.interrupted -> "Interrupted (barge-in)"
                    else -> "Failed"
                },
                valueColor = when {
                    metrics == null -> MutedSlate
                    metrics.playbackSucceeded -> HoloMint
                    metrics.interrupted -> AmberWarning
                    else -> AlertCrimson
                }
            )
            val errText = metrics?.errorMessage ?: voiceStatus.lastError
            if (!errText.isNullOrBlank()) {
                VoiceDiagLine("Last Synthesis Error", errText, valueColor = AlertCrimson)
            }
        }

        // 8. Voice Test & Multi-Language Sample Previews + Local Voice Pack Installer
        Spacer(Modifier.height(10.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
            Button(
                onClick = {
                    if (voiceStatus.isSpeaking) onStopVoicePreview()
                    else onPreviewVoice(null, settings.selectedVoiceLanguage)
                },
                colors = ButtonDefaults.buttonColors(
                    containerColor = if (voiceStatus.isSpeaking) AlertCrimson else HoloMint,
                    contentColor = if (voiceStatus.isSpeaking) StarlightWhite else ObsidianVoid
                ),
                modifier = Modifier.weight(1f).testTag("voice_studio_preview_button")
            ) {
                Icon(
                    imageVector = if (voiceStatus.isSpeaking) Icons.Default.Stop else Icons.AutoMirrored.Filled.VolumeUp,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp)
                )
                Spacer(Modifier.width(6.dp))
                Text(if (voiceStatus.isSpeaking) "Stop Voice Preview" else "Test Voice (${settings.selectedVoiceLanguage})")
            }
        }

        Spacer(Modifier.height(8.dp))
        Row(
            modifier = Modifier.horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            listOf("en-IN" to "Sample EN", "hi-IN" to "Sample HI", "bn-IN" to "Sample BN").forEach { (lang, label) ->
                OutlinedButton(
                    onClick = { onPreviewVoice(null, lang) },
                    modifier = Modifier.testTag("voice_sample_${lang.lowercase(Locale.ROOT)}")
                ) {
                    Text(label, style = MaterialTheme.typography.labelSmall)
                }
            }
            OutlinedButton(
                onClick = onOpenInstallTtsVoicePack,
                modifier = Modifier.testTag("install_tts_voice_pack_button")
            ) {
                Icon(Icons.Default.Download, contentDescription = null, modifier = Modifier.size(15.dp))
                Spacer(Modifier.width(4.dp))
                Text("Install Local Voice Packs", style = MaterialTheme.typography.labelSmall)
            }
        }

        if (installedEngines.isNotEmpty()) {
            Spacer(Modifier.height(8.dp))
            Text(
                text = "Detected Android TTS Engines: ${installedEngines.joinToString(", ") { if (it.isDefault) "${it.label} (Default)" else it.label }}",
                style = MaterialTheme.typography.labelSmall,
                color = MutedSlate
            )
        }
    }
}

@Composable
private fun VoiceDiagLine(
    label: String,
    value: String,
    valueColor: Color = StarlightWhite
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Text(label, style = MaterialTheme.typography.labelSmall, color = MutedSlate)
        Spacer(Modifier.width(8.dp))
        Text(value, style = MaterialTheme.typography.labelSmall, color = valueColor)
    }
}

@Composable
private fun StudioPill(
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

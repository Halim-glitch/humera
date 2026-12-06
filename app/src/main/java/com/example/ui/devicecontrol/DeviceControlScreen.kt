package com.example.ui.devicecontrol

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.Drawable
import android.view.KeyEvent
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.Apps
import androidx.compose.material.icons.filled.BatteryChargingFull
import androidx.compose.material.icons.filled.BatteryStd
import androidx.compose.material.icons.filled.Bluetooth
import androidx.compose.material.icons.filled.CameraAlt
import androidx.compose.material.icons.filled.DisplaySettings
import androidx.compose.material.icons.filled.FlashlightOff
import androidx.compose.material.icons.filled.FlashlightOn
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.LocationOn
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.LockOpen
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.RecordVoiceOver
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material.icons.filled.SkipPrevious
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.StarBorder
import androidx.compose.material.icons.filled.Storage
import androidx.compose.material.icons.filled.Wifi
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.domain.models.ActiveNotificationItem
import com.example.domain.models.DeviceTelemetry
import com.example.domain.models.InstalledAppInfo
import com.example.ui.components.HumeraGlassCard
import com.example.ui.components.StatusPillBadge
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

@Composable
fun DeviceControlScreen(
    telemetry: DeviceTelemetry,
    installedApps: List<InstalledAppInfo>,
    activeNotifications: List<ActiveNotificationItem>,
    isNotificationListenerEnabled: Boolean,
    onVolumeChange: (Int) -> Unit,
    onToggleFlashlight: () -> Unit,
    onOpenCamera: () -> Unit,
    onMediaKey: (Int) -> Unit,
    onOpenWifi: () -> Unit,
    onOpenBluetooth: () -> Unit,
    onOpenDisplay: () -> Unit,
    onOpenSound: () -> Unit,
    onOpenLocation: () -> Unit,
    onNavigateHome: () -> Unit,
    onOpenNotificationShade: () -> Unit,
    onOpenQuickSettings: () -> Unit,
    onOpenNotificationListenerSettings: () -> Unit,
    onLaunchApp: (String) -> Unit,
    onOpenAppSettings: (String) -> Unit,
    onToggleFavoriteApp: (String) -> Unit,
    onSetAppAlias: (String, String) -> Unit,
    isAccessibilityConnected: Boolean = false,
    isDeviceAdminLockActive: Boolean = false,
    onLockDevice: () -> Unit = {},
    onRequestUnlockPrompt: () -> Unit = {}
) {
    var volumeSlider by remember(telemetry.mediaVolumePercent) {
        mutableFloatStateOf(telemetry.mediaVolumePercent.toFloat())
    }
    var appSearch by remember { mutableStateOf("") }
    var aliasDialogApp by remember { mutableStateOf<InstalledAppInfo?>(null) }
    var aliasDraft by remember { mutableStateOf("") }

    val filteredApps = remember(installedApps, appSearch) {
        if (appSearch.isBlank()) installedApps
        else installedApps.filter {
            it.appName.contains(appSearch, ignoreCase = true) ||
                it.voiceAlias.contains(appSearch, ignoreCase = true) ||
                it.packageName.contains(appSearch, ignoreCase = true)
        }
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
                Text("DEVICE CONTROL", style = MaterialTheme.typography.headlineMedium, color = StarlightWhite)
                Spacer(Modifier.height(4.dp))
                Text(
                    text = "Real Android telemetry, supported controls, and launchable app hub.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        // LIVE TELEMETRY ROW
        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                TelemetryTile(
                    icon = if (telemetry.isCharging) Icons.Default.BatteryChargingFull else Icons.Default.BatteryStd,
                    title = "${telemetry.batteryLevel}%",
                    subtitle = if (telemetry.isCharging) "Charging" else "Battery",
                    accent = if (telemetry.batteryLevel > 20) HoloMint else AmberWarning,
                    modifier = Modifier.weight(1f)
                )
                TelemetryTile(
                    icon = Icons.Default.Wifi,
                    title = telemetry.networkStatus,
                    subtitle = if (telemetry.isOnline) "Connected" else "No Internet",
                    accent = if (telemetry.isOnline) NeonCyan else MutedSlate,
                    modifier = Modifier.weight(1f)
                )
                TelemetryTile(
                    icon = Icons.Default.Storage,
                    title = String.format("%.1f GB", telemetry.availableStorageGb),
                    subtitle = "Free Space",
                    accent = PlasmaViolet,
                    modifier = Modifier.weight(1f)
                )
            }
        }

        // VOLUME & MEDIA PLAYBACK CONTROL
        item {
            HumeraGlassCard {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.AutoMirrored.Filled.VolumeUp, contentDescription = null, tint = NeonCyan)
                        Spacer(Modifier.width(8.dp))
                        Text("MEDIA VOLUME", style = MaterialTheme.typography.labelLarge, color = NeonCyan)
                    }
                    Text("${volumeSlider.toInt()}%", style = MaterialTheme.typography.labelMedium, color = StarlightWhite)
                }
                Slider(
                    value = volumeSlider,
                    onValueChange = { volumeSlider = it },
                    onValueChangeFinished = { onVolumeChange(volumeSlider.toInt()) },
                    valueRange = 0f..100f,
                    colors = SliderDefaults.colors(
                        thumbColor = NeonCyan,
                        activeTrackColor = NeonCyan,
                        inactiveTrackColor = ObsidianVoid
                    ),
                    modifier = Modifier.testTag("volume_slider")
                )

                Spacer(Modifier.height(6.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceEvenly
                ) {
                    OutlinedButton(onClick = { onMediaKey(KeyEvent.KEYCODE_MEDIA_PREVIOUS) }) {
                        Icon(Icons.Default.SkipPrevious, contentDescription = "Previous track", tint = StarlightWhite)
                    }
                    Button(onClick = { onMediaKey(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE) }) {
                        Icon(Icons.Default.PlayArrow, contentDescription = "Play or pause media")
                        Spacer(Modifier.width(4.dp))
                        Text("Play / Pause")
                    }
                    OutlinedButton(onClick = { onMediaKey(KeyEvent.KEYCODE_MEDIA_NEXT) }) {
                        Icon(Icons.Default.SkipNext, contentDescription = "Next track", tint = StarlightWhite)
                    }
                }
            }
        }

        // HARDWARE & SYSTEM SHORTCUTS GRID
        item {
            HumeraGlassCard {
                Text("QUICK CONTROLS & SETTINGS", style = MaterialTheme.typography.labelLarge, color = NeonCyan)
                Spacer(Modifier.height(10.dp))
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                        ControlGridButton(
                            icon = if (telemetry.isFlashlightOn) Icons.Default.FlashlightOn else Icons.Default.FlashlightOff,
                            label = if (telemetry.isFlashlightOn) "Torch ON" else "Flashlight",
                            highlighted = telemetry.isFlashlightOn,
                            onClick = onToggleFlashlight,
                            modifier = Modifier.weight(1f).testTag("control_flashlight")
                        )
                        ControlGridButton(
                            icon = Icons.Default.CameraAlt,
                            label = "Camera AI",
                            highlighted = false,
                            onClick = onOpenCamera,
                            modifier = Modifier.weight(1f).testTag("control_camera")
                        )
                        ControlGridButton(
                            icon = Icons.Default.Wifi,
                            label = "Wi-Fi",
                            highlighted = false,
                            onClick = onOpenWifi,
                            modifier = Modifier.weight(1f)
                        )
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                        ControlGridButton(
                            icon = Icons.Default.Bluetooth,
                            label = "Bluetooth",
                            highlighted = false,
                            onClick = onOpenBluetooth,
                            modifier = Modifier.weight(1f)
                        )
                        ControlGridButton(
                            icon = Icons.Default.DisplaySettings,
                            label = "Display",
                            highlighted = false,
                            onClick = onOpenDisplay,
                            modifier = Modifier.weight(1f)
                        )
                        ControlGridButton(
                            icon = Icons.Default.LocationOn,
                            label = "Location",
                            highlighted = false,
                            onClick = onOpenLocation,
                            modifier = Modifier.weight(1f)
                        )
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                        ControlGridButton(
                            icon = Icons.AutoMirrored.Filled.VolumeUp,
                            label = "Sound",
                            highlighted = false,
                            onClick = onOpenSound,
                            modifier = Modifier.weight(1f)
                        )
                        ControlGridButton(
                            icon = Icons.Default.Notifications,
                            label = "Shade",
                            highlighted = false,
                            onClick = onOpenNotificationShade,
                            modifier = Modifier.weight(1f)
                        )
                        ControlGridButton(
                            icon = Icons.Default.Lock,
                            label = "Lock Phone",
                            highlighted = isAccessibilityConnected || isDeviceAdminLockActive,
                            onClick = onLockDevice,
                            modifier = Modifier.weight(1f).testTag("device_lock_button")
                        )
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                        ControlGridButton(
                            icon = Icons.Default.Home,
                            label = "Home",
                            highlighted = false,
                            onClick = onNavigateHome,
                            modifier = Modifier.weight(1f)
                        )
                        ControlGridButton(
                            icon = Icons.Default.Settings,
                            label = "Quick Settings",
                            highlighted = false,
                            onClick = onOpenQuickSettings,
                            modifier = Modifier.weight(1f)
                        )
                        ControlGridButton(
                            icon = Icons.Default.LockOpen,
                            label = if (telemetry.isDeviceLocked) "Unlock" else "Unlocked",
                            highlighted = telemetry.isDeviceLocked,
                            onClick = onRequestUnlockPrompt,
                            modifier = Modifier.weight(1f).testTag("device_unlock_button")
                        )
                    }
                }
                Spacer(Modifier.height(10.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    StatusPillBadge(
                        label = if (telemetry.isDeviceLocked) "LOCKED" else "UNLOCKED",
                        dotColor = if (telemetry.isDeviceLocked) AmberWarning else HoloMint
                    )
                    StatusPillBadge(
                        label = when {
                            isAccessibilityConnected -> "LOCK: ACCESSIBILITY"
                            isDeviceAdminLockActive -> "LOCK: DEVICE ADMIN"
                            else -> "LOCK: SETUP NEEDED"
                        },
                        dotColor = if (isAccessibilityConnected || isDeviceAdminLockActive) HoloMint else MutedSlate
                    )
                }
            }
        }

        // ACTIVE NOTIFICATIONS PANEL
        item {
            HumeraGlassCard(borderColor = GlassBorderSubtle) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("NOTIFICATIONS FEED", style = MaterialTheme.typography.labelLarge, color = NeonCyan)
                    if (!isNotificationListenerEnabled) {
                        TextButton(onClick = onOpenNotificationListenerSettings) {
                            Text("Authorize")
                        }
                    }
                }
                if (!isNotificationListenerEnabled) {
                    Text(
                        text = "Grant Notification Access in Android Settings to let Humera read non-sensitive notifications on demand.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                } else if (activeNotifications.isEmpty()) {
                    Text(
                        text = "No active third-party notifications right now.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                } else {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        activeNotifications.take(5).forEach { notif ->
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(12.dp))
                                    .background(ObsidianVoid.copy(alpha = 0.7f))
                                    .padding(10.dp)
                            ) {
                                Text(notif.appName.uppercase(), style = MaterialTheme.typography.labelSmall, color = NeonCyan)
                                Text(notif.title, style = MaterialTheme.typography.titleMedium, color = StarlightWhite, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                if (notif.text.isNotBlank()) {
                                    Text(notif.text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                }
                            }
                        }
                    }
                }
            }
        }

        // INSTALLED APPS LAUNCHER & VOICE ALIASES
        item {
            Column {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Default.Apps, contentDescription = null, tint = NeonCyan)
                    Spacer(Modifier.width(8.dp))
                    Text("INSTALLED APPS (${filteredApps.size})", style = MaterialTheme.typography.labelLarge, color = NeonCyan)
                }
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(
                    value = appSearch,
                    onValueChange = { appSearch = it },
                    placeholder = { Text("Search apps or custom voice aliases...") },
                    leadingIcon = { Icon(Icons.Default.Search, contentDescription = null, tint = NeonCyan) },
                    singleLine = true,
                    shape = RoundedCornerShape(14.dp),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = NeonCyan,
                        unfocusedBorderColor = GlassBorderSubtle,
                        focusedTextColor = StarlightWhite,
                        unfocusedTextColor = StarlightWhite
                    ),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("apps_search_input")
                )
            }
        }

        items(filteredApps.take(40), key = { it.packageName }) { app ->
            InstalledAppRow(
                app = app,
                onLaunch = { onLaunchApp(app.packageName) },
                onToggleFav = { onToggleFavoriteApp(app.packageName) },
                onEditAlias = {
                    aliasDialogApp = app
                    aliasDraft = app.voiceAlias
                },
                onOpenInfo = { onOpenAppSettings(app.packageName) }
            )
        }
    }

    aliasDialogApp?.let { targetApp ->
        AlertDialog(
            onDismissRequest = { aliasDialogApp = null },
            containerColor = DeepGlassSurface,
            titleContentColor = StarlightWhite,
            textContentColor = MaterialTheme.colorScheme.onSurfaceVariant,
            title = { Text("Voice Alias for ${targetApp.appName}") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        "Say \"Open <alias>\" to launch ${targetApp.appName} by voice.",
                        style = MaterialTheme.typography.bodyMedium
                    )
                    OutlinedTextField(
                        value = aliasDraft,
                        onValueChange = { aliasDraft = it },
                        singleLine = true,
                        placeholder = { Text("e.g. music, chat, browser") },
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedBorderColor = NeonCyan,
                            unfocusedBorderColor = GlassBorderSubtle,
                            focusedTextColor = StarlightWhite,
                            unfocusedTextColor = StarlightWhite
                        ),
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            },
            confirmButton = {
                Button(onClick = {
                    onSetAppAlias(aliasDraft, targetApp.packageName)
                    aliasDialogApp = null
                }) {
                    Text("Save Alias")
                }
            },
            dismissButton = {
                TextButton(onClick = { aliasDialogApp = null }) { Text("Cancel") }
            }
        )
    }
}

@Composable
private fun TelemetryTile(
    icon: ImageVector,
    title: String,
    subtitle: String,
    accent: Color,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(18.dp))
            .background(DeepGlassSurface)
            .border(1.dp, accent.copy(alpha = 0.45f), RoundedCornerShape(18.dp))
            .padding(12.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Icon(icon, contentDescription = null, tint = accent, modifier = Modifier.size(22.dp))
        Spacer(Modifier.height(6.dp))
        Text(title, style = MaterialTheme.typography.titleMedium, color = StarlightWhite, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text(subtitle, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
    }
}

@Composable
private fun ControlGridButton(
    icon: ImageVector,
    label: String,
    highlighted: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = modifier
            .clip(RoundedCornerShape(14.dp))
            .background(if (highlighted) NeonCyan.copy(alpha = 0.22f) else ObsidianVoid.copy(alpha = 0.72f))
            .border(
                1.dp,
                if (highlighted) NeonCyan else GlassBorderSubtle,
                RoundedCornerShape(14.dp)
            )
            .clickable(onClick = onClick)
            .padding(vertical = 12.dp, horizontal = 6.dp)
    ) {
        Icon(icon, contentDescription = null, tint = if (highlighted) NeonCyan else ElectricBlue, modifier = Modifier.size(22.dp))
        Spacer(Modifier.height(6.dp))
        Text(label, style = MaterialTheme.typography.labelSmall, color = StarlightWhite, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun InstalledAppRow(
    app: InstalledAppInfo,
    onLaunch: () -> Unit,
    onToggleFav: () -> Unit,
    onEditAlias: () -> Unit,
    onOpenInfo: () -> Unit
) {
    val iconBitmap = remember(app.packageName) { drawableToBitmap(app.icon) }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(DeepGlassSurface)
            .border(1.dp, if (app.isFavorite) GlassBorderCyan else GlassBorderSubtle, RoundedCornerShape(16.dp))
            .clickable(onClick = onLaunch)
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (iconBitmap != null) {
            Image(
                bitmap = iconBitmap.asImageBitmap(),
                contentDescription = "${app.appName} icon",
                modifier = Modifier
                    .size(40.dp)
                    .clip(RoundedCornerShape(10.dp))
            )
        } else {
            Box(
                modifier = Modifier
                    .size(40.dp)
                    .clip(CircleShape)
                    .background(ElectricBlue.copy(alpha = 0.25f)),
                contentAlignment = Alignment.Center
            ) {
                Icon(Icons.Default.Apps, contentDescription = null, tint = NeonCyan)
            }
        }
        Spacer(Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(app.appName, style = MaterialTheme.typography.titleMedium, color = StarlightWhite, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(
                text = if (app.voiceAlias.isNotBlank()) "Voice alias: \"${app.voiceAlias}\"" else app.packageName,
                style = MaterialTheme.typography.labelSmall,
                color = if (app.voiceAlias.isNotBlank()) HoloMint else MutedSlate,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
        IconButton(onClick = onToggleFav) {
            Icon(
                imageVector = if (app.isFavorite) Icons.Default.Star else Icons.Default.StarBorder,
                contentDescription = "Toggle favorite",
                tint = if (app.isFavorite) AmberWarning else MutedSlate
            )
        }
        IconButton(onClick = onEditAlias) {
            Icon(Icons.Default.RecordVoiceOver, contentDescription = "Set voice alias", tint = NeonCyan)
        }
        IconButton(onClick = onOpenInfo) {
            Icon(Icons.Default.Settings, contentDescription = "App info settings", tint = MutedSlate)
        }
    }
}

private fun drawableToBitmap(drawable: Drawable?): Bitmap? {
    if (drawable == null) return null
    return try {
        val w = drawable.intrinsicWidth.coerceIn(48, 96)
        val h = drawable.intrinsicHeight.coerceIn(48, 96)
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        drawable.setBounds(0, 0, canvas.width, canvas.height)
        drawable.draw(canvas)
        bmp
    } catch (_: Exception) {
        null
    }
}

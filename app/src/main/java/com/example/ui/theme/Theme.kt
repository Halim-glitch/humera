package com.example.ui.theme

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp

private val HumeraDarkColorScheme = darkColorScheme(
    primary = NeonCyan,
    onPrimary = ObsidianVoid,
    primaryContainer = Color(0xFF003B4A),
    onPrimaryContainer = Color(0xFFA6F7FF),
    secondary = ElectricBlue,
    onSecondary = StarlightWhite,
    secondaryContainer = Color(0xFF0E295E),
    onSecondaryContainer = Color(0xFFC2DCFF),
    tertiary = PlasmaViolet,
    onTertiary = StarlightWhite,
    tertiaryContainer = Color(0xFF341857),
    onTertiaryContainer = Color(0xFFE7CCFF),
    background = ObsidianVoid,
    onBackground = StarlightWhite,
    surface = AbyssalNavy,
    onSurface = StarlightWhite,
    surfaceVariant = DeepGlassSurface,
    onSurfaceVariant = IceBlueSecondary,
    surfaceContainerLow = AbyssalNavy,
    surfaceContainer = DeepGlassSurface,
    surfaceContainerHigh = ElevatedGlassSurface,
    outline = GlassBorderCyan,
    outlineVariant = GlassBorderSubtle,
    error = AlertCrimson,
    onError = StarlightWhite,
    errorContainer = Color(0xFF4D0B20),
    onErrorContainer = Color(0xFFFFB3C6)
)

val HumeraShapes = Shapes(
    small = RoundedCornerShape(12.dp),
    medium = RoundedCornerShape(18.dp),
    large = RoundedCornerShape(24.dp),
    extraLarge = RoundedCornerShape(32.dp)
)

@Composable
fun HumeraTheme(
    content: @Composable () -> Unit
) {
    MaterialTheme(
        colorScheme = HumeraDarkColorScheme,
        typography = Typography,
        shapes = HumeraShapes,
        content = content
    )
}

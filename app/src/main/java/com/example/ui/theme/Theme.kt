package com.example.ui.theme

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.unit.dp

private val LumenDarkColorScheme = darkColorScheme(
    primary = LavenderPrimary,
    onPrimary = ObsidianBlack,
    primaryContainer = LavenderContainer,
    onPrimaryContainer = OnLavenderContainer,
    secondary = LavenderDeep,
    onSecondary = ObsidianBlack,
    secondaryContainer = ObsidianGlassElevated,
    onSecondaryContainer = InkPrimary,
    tertiary = CalibratedEmerald,
    background = ObsidianBlack,
    onBackground = InkPrimary,
    surface = ObsidianSurface,
    onSurface = InkPrimary,
    surfaceVariant = ObsidianGlass,
    onSurfaceVariant = InkSecondary,
    outline = GlassBorder,
    outlineVariant = GlassBorderSubtle,
    error = ClippingAlertRed,
    onError = ObsidianBlack
)

val LumenShapes = Shapes(
    small = RoundedCornerShape(12.dp),
    medium = RoundedCornerShape(18.dp),
    large = RoundedCornerShape(26.dp),
    extraLarge = RoundedCornerShape(32.dp)
)

@Composable
fun LumenRawTheme(
    content: @Composable () -> Unit
) {
    MaterialTheme(
        colorScheme = LumenDarkColorScheme,
        typography = LumenRawTypography,
        shapes = LumenShapes,
        content = content
    )
}

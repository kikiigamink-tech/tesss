package com.nativerender.engine.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

val StudioBg = Color(0xFF0D1117)
val StudioSurface = Color(0xFF161B22)
val StudioBorder = Color(0xFF30363D)
val StudioAccent = Color(0xFF3B82F6)
val StudioGreen = Color(0xFF22C55E)
val StudioAmber = Color(0xFFF59E0B)
val StudioRed = Color(0xFFEF4444)
val TextPrimary = Color(0xFFE6EDF3)
val TextSecondary = Color(0xFF8B949E)

private val DarkColors = darkColorScheme(
    primary = StudioAccent,
    secondary = StudioGreen,
    background = StudioBg,
    surface = StudioSurface,
    onPrimary = Color.White,
    onBackground = TextPrimary,
    onSurface = TextPrimary,
    error = StudioRed
)

@Composable
fun NativeRenderTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = DarkColors,
        content = content
    )
}

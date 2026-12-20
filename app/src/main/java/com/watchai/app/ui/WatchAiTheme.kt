package com.watchai.app.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

private val WatchColors = darkColorScheme(
    primary = Color(0xFFA7C8FF),
    onPrimary = Color(0xFF09234B),
    primaryContainer = Color(0xFF153664),
    onPrimaryContainer = Color(0xFFD9E6FF),
    secondary = Color(0xFFB8CAEA),
    background = Color(0xFF030814),
    onBackground = Color(0xFFF0F4FF),
    surface = Color(0xFF0C1525),
    onSurface = Color(0xFFF0F4FF),
    surfaceVariant = Color(0xFF17243A),
    onSurfaceVariant = Color(0xFFB6C5DF),
    outline = Color(0xFF40516E),
    error = Color(0xFFFFB4AB),
)

@Composable
fun WatchAiTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = WatchColors, content = content)
}

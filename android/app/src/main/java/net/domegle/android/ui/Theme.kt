package net.domegle.android.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

private val DarkColors = darkColorScheme(
    primary = Color(0xFF5B8CFF),
    onPrimary = Color(0xFF06101F),
    primaryContainer = Color(0xFF2B4A8F),
    onPrimaryContainer = Color(0xFFE7EBF3),
    background = Color(0xFF0B0D12),
    onBackground = Color(0xFFE7EBF3),
    surface = Color(0xFF141821),
    onSurface = Color(0xFFE7EBF3),
    surfaceVariant = Color(0xFF1B2130),
    onSurfaceVariant = Color(0xFF8F9BB3),
    error = Color(0xFFF0616D),
)

private val LightColors = lightColorScheme(
    primary = Color(0xFF2D5BD6),
    background = Color(0xFFF7F8FB),
    surface = Color(0xFFFFFFFF),
    surfaceVariant = Color(0xFFE9ECF4),
    onSurfaceVariant = Color(0xFF5A6478),
    error = Color(0xFFC13440),
)

@Composable
fun DomegleTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    content: @Composable () -> Unit,
) {
    MaterialTheme(
        colorScheme = if (darkTheme) DarkColors else LightColors,
        content = content,
    )
}

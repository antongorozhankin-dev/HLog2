package net.slvrprojects.hlog2.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

private val Hlog2Colors = darkColorScheme(
    primary = Color(0xFF6FD3A0),
    onPrimary = Color(0xFF06210F),
    secondary = Color(0xFF8FB3D9),
    background = Color(0xFF101214),
    onBackground = Color(0xFFE6E8EA),
    surface = Color(0xFF1A1D21),
    onSurface = Color(0xFFE6E8EA),
    surfaceVariant = Color(0xFF23272B),
    onSurfaceVariant = Color(0xFFB4BCC4),
    error = Color(0xFFE07A7A),
)

@Composable
fun Hlog2Theme(
    @Suppress("UNUSED_PARAMETER") darkTheme: Boolean = isSystemInDarkTheme(),
    content: @Composable () -> Unit,
) {
    MaterialTheme(
        colorScheme = Hlog2Colors,
        content = content,
    )
}

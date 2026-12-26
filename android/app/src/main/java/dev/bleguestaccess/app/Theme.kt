package dev.bleguestaccess.app

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

// Built around the green of the app icon.
private val lightColors = lightColorScheme(
    primary = Color(0xFF17806D),
    onPrimary = Color.White,
    primaryContainer = Color(0xFFBFE3D6),
    onPrimaryContainer = Color(0xFF0B4A48),
    secondary = Color(0xFF4B635C),
    onSecondary = Color.White,
    secondaryContainer = Color(0xFFCDE8DF),
    onSecondaryContainer = Color(0xFF07201A),
    background = Color(0xFFF1F5F3),
    onBackground = Color(0xFF181D1B),
    surface = Color(0xFFF1F5F3),
    onSurface = Color(0xFF181D1B),
    surfaceVariant = Color(0xFFDBE5E0),
    onSurfaceVariant = Color(0xFF4B5551),
    surfaceContainerLowest = Color.White,
    surfaceContainerLow = Color.White,
    surfaceContainer = Color(0xFFE9EFEC),
    surfaceContainerHigh = Color(0xFFE4EAE7),
    surfaceContainerHighest = Color(0xFFDEE4E1),
    outline = Color(0xFF6F7975),
    outlineVariant = Color(0xFFBFC9C4),
)

private val darkColors = darkColorScheme(
    primary = Color(0xFF84D6C2),
    onPrimary = Color(0xFF00382E),
    primaryContainer = Color(0xFF0B5A4C),
    onPrimaryContainer = Color(0xFFBFE3D6),
    secondary = Color(0xFFB2CCC3),
    onSecondary = Color(0xFF1D352E),
    secondaryContainer = Color(0xFF344C45),
    onSecondaryContainer = Color(0xFFCDE8DF),
    background = Color(0xFF0F1513),
    onBackground = Color(0xFFDEE4E1),
    surface = Color(0xFF0F1513),
    onSurface = Color(0xFFDEE4E1),
    surfaceVariant = Color(0xFF3F4945),
    onSurfaceVariant = Color(0xFFBFC9C4),
    surfaceContainerLowest = Color(0xFF0A0F0E),
    surfaceContainerLow = Color(0xFF1B211F),
    surfaceContainer = Color(0xFF1F2523),
    surfaceContainerHigh = Color(0xFF29302D),
    surfaceContainerHighest = Color(0xFF343B38),
    outline = Color(0xFF89938F),
    outlineVariant = Color(0xFF3F4945),
)

@Composable
fun GuestAccessTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = if (isSystemInDarkTheme()) darkColors else lightColors, content = content)
}

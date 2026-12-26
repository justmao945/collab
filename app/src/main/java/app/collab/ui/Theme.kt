package app.collab.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

private val LightColors = lightColorScheme(
    primary = Color(0xFF1F6F5C),
    onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFFD5EFE5),
    onPrimaryContainer = Color(0xFF0A2C23),
    secondary = Color(0xFF4B6359),
    onSecondary = Color(0xFFFFFFFF),
    secondaryContainer = Color(0xFFE4ECE7),
    onSecondaryContainer = Color(0xFF17231E),
    tertiary = Color(0xFF8A5A2B),
    onTertiary = Color(0xFFFFFFFF),
    background = Color(0xFFFAF8F3),
    onBackground = Color(0xFF1C1B17),
    surface = Color(0xFFFFFDF8),
    onSurface = Color(0xFF1C1B17),
    surfaceVariant = Color(0xFFEDE8DE),
    onSurfaceVariant = Color(0xFF5C5A52),
    outline = Color(0xFF8A867C),
    outlineVariant = Color(0xFFD6D0C4),
    error = Color(0xFFB3261E),
    onError = Color(0xFFFFFFFF),
    errorContainer = Color(0xFFF9DEDC),
    onErrorContainer = Color(0xFF410E0B),
)

private val DarkColors = darkColorScheme(
    primary = Color(0xFF7FD6BC),
    onPrimary = Color(0xFF00382C),
    primaryContainer = Color(0xFF1B4E41),
    onPrimaryContainer = Color(0xFFD5EFE5),
    secondary = Color(0xFFB2CCC0),
    onSecondary = Color(0xFF1E352C),
    secondaryContainer = Color(0xFF2A3B33),
    onSecondaryContainer = Color(0xFFD9E6DF),
    tertiary = Color(0xFFE7B98A),
    onTertiary = Color(0xFF4A2A0B),
    background = Color(0xFF121310),
    onBackground = Color(0xFFECEAE3),
    surface = Color(0xFF1A1B17),
    onSurface = Color(0xFFECEAE3),
    surfaceVariant = Color(0xFF262721),
    onSurfaceVariant = Color(0xFFC6C3B9),
    outline = Color(0xFF918F85),
    outlineVariant = Color(0xFF3A3B34),
    error = Color(0xFFF2B8B5),
    onError = Color(0xFF601410),
    errorContainer = Color(0xFF8C1D18),
    onErrorContainer = Color(0xFFF9DEDC),
)

@Composable
fun CollabTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    content: @Composable () -> Unit,
) {
    MaterialTheme(
        colorScheme = if (darkTheme) DarkColors else LightColors,
        content = content,
    )
}

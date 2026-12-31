package app.collab.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * Quiet craft-inspired palette: neutral paper canvas, one indigo accent, restrained semantic
 * tones. Status bars/icons follow the system light or dark appearance.
 */
private val LightColors = lightColorScheme(
    primary = Color(0xFF5B55E7),
    onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFFECEBFF),
    onPrimaryContainer = Color(0xFF3D38B3),
    inversePrimary = Color(0xFFC5C2FF),
    secondary = Color(0xFF565C70),
    onSecondary = Color(0xFFFFFFFF),
    secondaryContainer = Color(0xFFE8EAF2),
    onSecondaryContainer = Color(0xFF232636),
    tertiary = Color(0xFFA45A2A),
    onTertiary = Color(0xFFFFFFFF),
    tertiaryContainer = Color(0xFFF7E8DA),
    onTertiaryContainer = Color(0xFF4A2A0B),
    background = Color(0xFFF5F6FA),
    onBackground = Color(0xFF14161D),
    surface = Color(0xFFFFFFFF),
    onSurface = Color(0xFF14161D),
    surfaceVariant = Color(0xFFEBEDF4),
    onSurfaceVariant = Color(0xFF5D6372),
    surfaceTint = Color(0xFF5B55E7),
    inverseSurface = Color(0xFF2A2D38),
    inverseOnSurface = Color(0xFFF2F3F8),
    outline = Color(0xFF7B8192),
    outlineVariant = Color(0xFFD9DCE7),
    scrim = Color(0xFF0C0E14),
    surfaceBright = Color(0xFFFFFFFF),
    surfaceDim = Color(0xFFE7E9F0),
    surfaceContainerLowest = Color(0xFFFFFFFF),
    surfaceContainerLow = Color(0xFFF9FAFD),
    surfaceContainer = Color(0xFFF1F2F8),
    surfaceContainerHigh = Color(0xFFEAECF4),
    surfaceContainerHighest = Color(0xFFE3E6EF),
    error = Color(0xFFC3494D),
    onError = Color(0xFFFFFFFF),
    errorContainer = Color(0xFFFBE9EA),
    onErrorContainer = Color(0xFF6B1A1F),
)

private val DarkColors = darkColorScheme(
    primary = Color(0xFF9D98FF),
    onPrimary = Color(0xFF17144E),
    primaryContainer = Color(0xFF2A2856),
    onPrimaryContainer = Color(0xFFDEDCFF),
    inversePrimary = Color(0xFF5B55E7),
    secondary = Color(0xFFB7BDCF),
    onSecondary = Color(0xFF242836),
    secondaryContainer = Color(0xFF2A2F3C),
    onSecondaryContainer = Color(0xFFE3E6F0),
    tertiary = Color(0xFFE5B38A),
    onTertiary = Color(0xFF46280D),
    tertiaryContainer = Color(0xFF4A3320),
    onTertiaryContainer = Color(0xFFF7E3D0),
    background = Color(0xFF0E1015),
    onBackground = Color(0xFFF2F3F8),
    surface = Color(0xFF171A22),
    onSurface = Color(0xFFF2F3F8),
    surfaceVariant = Color(0xFF232733),
    onSurfaceVariant = Color(0xFFA6ACBC),
    surfaceTint = Color(0xFF9D98FF),
    inverseSurface = Color(0xFFF2F3F8),
    inverseOnSurface = Color(0xFF2A2D38),
    outline = Color(0xFF7F8698),
    outlineVariant = Color(0xFF303544),
    scrim = Color(0xFF000000),
    surfaceBright = Color(0xFF282D3A),
    surfaceDim = Color(0xFF0E1015),
    surfaceContainerLowest = Color(0xFF11131A),
    surfaceContainerLow = Color(0xFF14171E),
    surfaceContainer = Color(0xFF1A1E27),
    surfaceContainerHigh = Color(0xFF202530),
    surfaceContainerHighest = Color(0xFF282D3A),
    error = Color(0xFFF28B8E),
    onError = Color(0xFF4A0E12),
    errorContainer = Color(0xFF4B1B1F),
    onErrorContainer = Color(0xFFFFDADB),
)

@Immutable
data class CollabColors(
    val userBubble: Color,
    val onUserBubble: Color,
    val brandStart: Color,
    val brandEnd: Color,
    val cardBorder: Color,
    val chevron: Color,
    val badge: Color,
    val onBadge: Color,
)

private val LightCollabColors = CollabColors(
    userBubble = Color(0xFF5B55E7),
    onUserBubble = Color(0xFFFFFFFF),
    brandStart = Color(0xFF5B55E7),
    brandEnd = Color(0xFF2F9A92),
    cardBorder = Color(0xFFDDE0EA),
    chevron = Color(0xFFA2A8B8),
    badge = Color(0xFFD6545A),
    onBadge = Color(0xFFFFFFFF),
)

private val DarkCollabColors = CollabColors(
    userBubble = Color(0xFF4A45C4),
    onUserBubble = Color(0xFFFFFFFF),
    brandStart = Color(0xFF908BFF),
    brandEnd = Color(0xFF45B6AB),
    cardBorder = Color(0xFF2E3342),
    chevron = Color(0xFF777E91),
    badge = Color(0xFFF28B8E),
    onBadge = Color(0xFF3F0B0E),
)

val LocalCollabColors = staticCompositionLocalOf { LightCollabColors }

private val CollabShapes = Shapes(
    extraSmall = RoundedCornerShape(8.dp),
    small = RoundedCornerShape(12.dp),
    medium = RoundedCornerShape(16.dp),
    large = RoundedCornerShape(20.dp),
    extraLarge = RoundedCornerShape(26.dp),
)

private val CollabTypography = Typography(
    headlineSmall = TextStyle(
        fontWeight = FontWeight.SemiBold,
        fontSize = 22.sp,
        lineHeight = 29.sp,
        letterSpacing = (-0.1).sp,
    ),
    titleLarge = TextStyle(
        fontWeight = FontWeight.SemiBold,
        fontSize = 20.sp,
        lineHeight = 27.sp,
        letterSpacing = (-0.1).sp,
    ),
    titleMedium = TextStyle(
        fontWeight = FontWeight.SemiBold,
        fontSize = 16.sp,
        lineHeight = 23.sp,
    ),
    titleSmall = TextStyle(
        fontWeight = FontWeight.SemiBold,
        fontSize = 14.5.sp,
        lineHeight = 20.sp,
    ),
    bodyLarge = TextStyle(
        fontWeight = FontWeight.Normal,
        fontSize = 16.sp,
        lineHeight = 25.sp,
    ),
    bodyMedium = TextStyle(
        fontWeight = FontWeight.Normal,
        fontSize = 14.5.sp,
        lineHeight = 22.sp,
    ),
    bodySmall = TextStyle(
        fontWeight = FontWeight.Normal,
        fontSize = 12.5.sp,
        lineHeight = 19.sp,
    ),
    labelLarge = TextStyle(
        fontWeight = FontWeight.Medium,
        fontSize = 14.sp,
        lineHeight = 20.sp,
    ),
    labelMedium = TextStyle(
        fontWeight = FontWeight.Medium,
        fontSize = 12.sp,
        lineHeight = 16.sp,
        letterSpacing = 0.2.sp,
    ),
    labelSmall = TextStyle(
        fontWeight = FontWeight.Medium,
        fontSize = 11.sp,
        lineHeight = 15.sp,
        letterSpacing = 0.2.sp,
    ),
)

/**
 * Explicit type-scale entries for local overrides so screens use named sizes instead of hardcoded
 * `fontSize = N.sp` values. Keeps MaterialTheme roles as the default source of text styles.
 */
object CollabTypes {
    val FinePrint = TextStyle(fontSize = 11.5.sp, lineHeight = 16.sp)
    val NodeMeta = TextStyle(fontSize = 12.5.sp, lineHeight = 19.sp)
    val ScreenTitle = TextStyle(fontSize = 20.sp, lineHeight = 27.sp)
    val RowTitle = TextStyle(fontSize = 15.5.sp, lineHeight = 21.sp)
    val FieldLabel = TextStyle(fontSize = 12.sp, lineHeight = 17.sp)
}

@Composable
fun CollabTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    content: @Composable () -> Unit,
) {
    CompositionLocalProvider(
        LocalCollabColors provides if (darkTheme) DarkCollabColors else LightCollabColors,
    ) {
        MaterialTheme(
            colorScheme = if (darkTheme) DarkColors else LightColors,
            typography = CollabTypography,
            shapes = CollabShapes,
            content = content,
        )
    }
}

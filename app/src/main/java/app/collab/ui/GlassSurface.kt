package app.collab.ui

import android.os.Build
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.chrisbanes.haze.HazeState
import dev.chrisbanes.haze.HazeStyle
import dev.chrisbanes.haze.HazeTint
import dev.chrisbanes.haze.hazeChild

/**
 * Frosted-glass tokens for timeline cards. Pure and JVM-testable: [supportsBlur] gates the
 * RenderEffect path (API 31+); older platforms draw [fallbackColor] with the same geometry.
 */
internal data class GlassSpec(
    val backgroundColor: Color,
    val tint: Color,
    val blurRadius: Dp,
    val borderColor: Color,
    val fallbackColor: Color,
) {
    fun withBlur(radius: Dp): GlassSpec = copy(blurRadius = radius)

    companion object {
        const val MIN_BLUR_API = 31
        val DarkSurface = Color(0xFF171A22)
        val DarkBorder = Color(0xFF2E3342)
        val LightBorder = Color(0xFFDDE0EA)
        val DarkBlur = 16.dp
        val LightBlur = 14.dp
        val ReducedBlur = 12.dp
        val ErrorBlur = 12.dp

        fun supportsBlur(sdk: Int): Boolean = sdk >= MIN_BLUR_API

        fun effectiveBlur(blurRadius: Dp, sdk: Int): Dp =
            if (supportsBlur(sdk)) blurRadius else 0.dp

        fun card(dark: Boolean): GlassSpec = if (dark) {
            GlassSpec(
                backgroundColor = DarkSurface.copy(alpha = 0.55f),
                tint = Color.White.copy(alpha = 0.06f),
                blurRadius = DarkBlur,
                borderColor = DarkBorder,
                fallbackColor = DarkSurface.copy(alpha = 0.92f),
            )
        } else {
            GlassSpec(
                backgroundColor = Color.White.copy(alpha = 0.62f),
                tint = Color.White.copy(alpha = 0.20f),
                blurRadius = LightBlur,
                borderColor = LightBorder,
                fallbackColor = Color.White.copy(alpha = 0.92f),
            )
        }

        fun userBubble(dark: Boolean, base: Color): GlassSpec = card(dark).copy(
            backgroundColor = base.copy(alpha = if (dark) 0.86f else 0.90f),
            fallbackColor = base.copy(alpha = 0.94f),
            borderColor = Color.Transparent,
        )

        fun error(dark: Boolean, errorContainer: Color): GlassSpec = card(dark).copy(
            backgroundColor = errorContainer.copy(alpha = 0.78f),
            blurRadius = ErrorBlur,
            fallbackColor = errorContainer.copy(alpha = 0.94f),
        )

        fun forStreaming(spec: GlassSpec, directorActive: Boolean): GlassSpec =
            if (directorActive) spec.withBlur(ReducedBlur) else spec
    }
}

/** Haze child on API 31+, flat translucent tinted fallback with identical geometry below. */
@Composable
internal fun Modifier.glassSurface(
    hazeState: HazeState?,
    shape: Shape,
    spec: GlassSpec,
    border: Boolean = true,
): Modifier {
    val base = this.clip(shape)
    val layered = if (hazeState != null && GlassSpec.supportsBlur(Build.VERSION.SDK_INT)) {
        base.hazeChild(
            state = hazeState,
            style = HazeStyle(
                backgroundColor = spec.backgroundColor,
                tint = HazeTint(spec.tint),
                blurRadius = spec.blurRadius,
                noiseFactor = 0f,
            ),
        )
    } else {
        base.background(spec.fallbackColor)
    }
    return if (border) layered.border(1.dp, spec.borderColor, shape) else layered
}

@Composable
internal fun GlassCard(
    hazeState: HazeState?,
    spec: GlassSpec,
    modifier: Modifier = Modifier,
    shape: Shape = RoundedCornerShape(20.dp),
    border: Boolean = true,
    content: @Composable BoxScope.() -> Unit,
) {
    Box(modifier = modifier.glassSurface(hazeState, shape, spec, border), content = content)
}

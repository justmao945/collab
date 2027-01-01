package app.collab.ui

import android.os.Build
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.lerp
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

private const val BLUR_FADE_MS = 180

private object AlwaysBlurred : State<Boolean> {
    override val value: Boolean = false
}

/**
 * True while the timeline is scrolling (and briefly after it settles). Glass cards read this
 * inside their backdrop layer only, so flipping it never recomposes card content.
 */
internal val LocalGlassSolid = compositionLocalOf<State<Boolean>> { AlwaysBlurred }

/** Background layer for [GlassCard]; the only composable that observes [LocalGlassSolid]. */
@Composable
internal fun GlassBackdrop(
    hazeState: HazeState?,
    shape: Shape,
    spec: GlassSpec,
    modifier: Modifier = Modifier,
    border: Boolean = true,
) {
    val solid by LocalGlassSolid.current
    val blurSupported = hazeState != null && GlassSpec.supportsBlur(Build.VERSION.SDK_INT)
    val blurAlpha by animateFloatAsState(
        targetValue = if (solid || !blurSupported) 0f else 1f,
        animationSpec = tween(durationMillis = BLUR_FADE_MS),
        label = "glass blur fade",
    )
    var layered = modifier.clip(shape)
    layered = if (blurSupported && !solid) {
        val fade = blurAlpha
        layered
            .background(spec.fallbackColor)
            .hazeChild(
                state = hazeState!!,
                style = HazeStyle(
                    backgroundColor = lerp(spec.fallbackColor, spec.backgroundColor, fade),
                    tint = HazeTint(lerp(Color.Transparent, spec.tint, fade)),
                    blurRadius = spec.blurRadius * fade,
                    noiseFactor = 0f,
                ),
            )
    } else {
        layered.background(spec.fallbackColor)
    }
    if (border) layered = layered.border(1.dp, spec.borderColor, shape)
    Box(modifier = layered)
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
    Box(modifier = modifier) {
        GlassBackdrop(
            hazeState = hazeState,
            shape = shape,
            spec = spec,
            border = border,
            modifier = Modifier.matchParentSize(),
        )
        content()
    }
}

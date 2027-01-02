package app.collab.ui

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
import androidx.compose.ui.unit.dp

/**
 * Opaque surface tokens for cards and bubbles. Pure and JVM-testable: every surface is drawn at
 * full alpha over the wallpaper with the same geometry as the old glass layer.
 */
internal data class GlassSpec(
    val surfaceColor: Color,
    val borderColor: Color,
) {
    companion object {
        val DarkSurface = Color(0xFF171A22)
        val LightSurface = Color.White
        val DarkBorder = Color(0xFF2E3342)
        val LightBorder = Color(0xFFDDE0EA)

        fun card(dark: Boolean): GlassSpec = if (dark) {
            GlassSpec(
                surfaceColor = DarkSurface,
                borderColor = DarkBorder,
            )
        } else {
            GlassSpec(
                surfaceColor = LightSurface,
                borderColor = LightBorder,
            )
        }

        /** Translucent task card over the chat wallpaper, still high-contrast and readable. */
        fun timelineTask(dark: Boolean): GlassSpec = card(dark).let { base ->
            GlassSpec(
                surfaceColor = base.surfaceColor.copy(alpha = if (dark) 0.56f else 0.74f),
                borderColor = base.borderColor.copy(alpha = 0.62f),
            )
        }

        fun userBubble(dark: Boolean, base: Color): GlassSpec = card(dark).copy(
            surfaceColor = base.copy(alpha = 1f),
            borderColor = Color.Transparent,
        )

        fun error(dark: Boolean, errorContainer: Color): GlassSpec = card(dark).copy(
            surfaceColor = errorContainer.copy(alpha = 1f),
        )
    }
}

/** Opaque background layer for [GlassCard]. */
@Composable
internal fun GlassBackdrop(
    shape: Shape,
    spec: GlassSpec,
    modifier: Modifier = Modifier,
    border: Boolean = true,
) {
    var layered = modifier
        .clip(shape)
        .background(spec.surfaceColor)
    if (border) layered = layered.border(1.dp, spec.borderColor, shape)
    Box(modifier = layered)
}

@Composable
internal fun GlassCard(
    spec: GlassSpec,
    modifier: Modifier = Modifier,
    shape: Shape = RoundedCornerShape(20.dp),
    border: Boolean = true,
    content: @Composable BoxScope.() -> Unit,
) {
    Box(modifier = modifier) {
        GlassBackdrop(
            shape = shape,
            spec = spec,
            border = border,
            modifier = Modifier.matchParentSize(),
        )
        content()
    }
}

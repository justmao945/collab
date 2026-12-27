package app.collab.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * Collab's assistant identity tile: a lightweight interpretation of the launcher artwork
 * (`ic_launcher_foreground`), with the back session window peeking behind the front terminal
 * window and its `>_` prompt. Drawn in Compose so it stays crisp at 24dp, follows the theme's
 * brand gradient, and keeps its white window readable over light and dark wallpapers.
 *
 * Callers pass a content description only when the mark stands alone; beside the visible
 * "Collab" label it stays decorative to avoid duplicate screen-reader output.
 */
@Composable
fun CollabMark(
    size: Dp = 24.dp,
    modifier: Modifier = Modifier,
    contentDescription: String? = null,
) {
    val colors = LocalCollabColors.current
    val shape = RoundedCornerShape(size * 0.27f)
    val accessibleModifier = if (contentDescription == null) {
        Modifier
    } else {
        Modifier.semantics { this.contentDescription = contentDescription }
    }
    Box(
        modifier = modifier
            .size(size)
            .clip(shape)
            .background(Brush.linearGradient(listOf(colors.brandStart, colors.brandEnd)))
            .then(accessibleModifier),
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val unit = this.size.minDimension
            // Slightly deepen the brand gradient so the white terminal window stays crisp in both
            // palettes and against busy or light wallpapers.
            drawRect(color = Color(0xFF0B1424).copy(alpha = 0.18f))

            // Back session window peeking out from the upper right.
            val backTopLeft = Offset(unit * 0.34f, unit * 0.16f)
            val backSize = Size(unit * 0.48f, unit * 0.44f)
            val backCorner = CornerRadius(unit * 0.11f, unit * 0.11f)
            drawRoundRect(
                color = Color.White.copy(alpha = 0.30f),
                topLeft = backTopLeft,
                size = backSize,
                cornerRadius = backCorner,
            )
            drawRoundRect(
                color = Color.White.copy(alpha = 0.68f),
                topLeft = backTopLeft,
                size = backSize,
                cornerRadius = backCorner,
                style = Stroke(width = unit * 0.038f),
            )

            // Front terminal window with the launcher's prompt chevron and teal cursor.
            drawRoundRect(
                color = Color.White,
                topLeft = Offset(unit * 0.16f, unit * 0.38f),
                size = Size(unit * 0.52f, unit * 0.46f),
                cornerRadius = CornerRadius(unit * 0.12f, unit * 0.12f),
            )
            val promptColor = Color(0xFF0B1424)
            val promptStroke = unit * 0.055f
            drawLine(
                color = promptColor,
                start = Offset(unit * 0.25f, unit * 0.50f),
                end = Offset(unit * 0.33f, unit * 0.58f),
                strokeWidth = promptStroke,
                cap = StrokeCap.Round,
            )
            drawLine(
                color = promptColor,
                start = Offset(unit * 0.33f, unit * 0.58f),
                end = Offset(unit * 0.25f, unit * 0.66f),
                strokeWidth = promptStroke,
                cap = StrokeCap.Round,
            )
            drawLine(
                color = Color(0xFF0F766E),
                start = Offset(unit * 0.42f, unit * 0.66f),
                end = Offset(unit * 0.56f, unit * 0.66f),
                strokeWidth = promptStroke,
                cap = StrokeCap.Round,
            )
        }
    }
}

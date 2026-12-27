package app.collab.ui

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/** Craft-style thin progress ring: accent value arc over a muted track, rounded caps. */
@Composable
fun ProgressRing(
    progress: Int?,
    indeterminate: Boolean,
    modifier: Modifier = Modifier,
    strokeWidth: Dp = 2.dp,
    valueColor: Color = MaterialTheme.colorScheme.primary,
    trackColor: Color = MaterialTheme.colorScheme.outlineVariant,
) {
    val rotation = if (indeterminate) {
        val transition = rememberInfiniteTransition(label = "ring sweep")
        val angle by transition.animateFloat(
            initialValue = 0f,
            targetValue = 360f,
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = 1_600, easing = LinearEasing),
                repeatMode = RepeatMode.Restart,
            ),
            label = "ring sweep angle",
        )
        angle
    } else {
        0f
    }
    Canvas(modifier = modifier) {
        val strokePx = strokeWidth.toPx()
        val arcSize = Size(size.width - strokePx, size.height - strokePx)
        val topLeft = Offset(strokePx / 2f, strokePx / 2f)
        drawArc(
            color = trackColor,
            startAngle = 0f,
            sweepAngle = 360f,
            useCenter = false,
            topLeft = topLeft,
            size = arcSize,
            style = Stroke(width = strokePx),
        )
        val style = Stroke(width = strokePx, cap = StrokeCap.Round)
        if (indeterminate) {
            drawArc(
                color = valueColor,
                startAngle = rotation - 90f,
                sweepAngle = 92f,
                useCenter = false,
                topLeft = topLeft,
                size = arcSize,
                style = style,
            )
        } else {
            val percent = (progress ?: 0).coerceIn(0, 100)
            if (percent > 0) {
                drawArc(
                    color = valueColor,
                    startAngle = -90f,
                    sweepAngle = 360f * percent / 100f,
                    useCenter = false,
                    topLeft = topLeft,
                    size = arcSize,
                    style = style,
                )
            }
        }
    }
}

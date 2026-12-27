package app.collab.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import app.collab.FunctionItem

/** Function sheet tiles share one radius, glyph weight and muted jewel-tone gradient family. */
@Composable
fun CraftFunctionIcon(
    item: FunctionItem,
    modifier: Modifier = Modifier,
    size: Dp = 52.dp,
) {
    val colors = when (item) {
        FunctionItem.TASKS -> listOf(Color(0xFF6C67F2), Color(0xFF4D47D2))
        // Craft's Settings App tile is a lit silver badge; the white gear reads as silver metal.
        FunctionItem.SETTINGS -> listOf(Color(0xFFE2E8F0), Color(0xFFA9B5C6))
    }
    val shape = RoundedCornerShape(16.dp)
    Box(
        modifier = modifier
            .size(size)
            .shadow(elevation = 5.dp, shape = shape, clip = false)
            .clip(shape)
            .background(Brush.linearGradient(colors)),
        contentAlignment = Alignment.Center,
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val w = this.size.width
            val h = this.size.height
            val stroke = w * 0.072f
            when (item) {
                FunctionItem.TASKS -> {
                    for (i in 0 until 3) {
                        val y = h * (0.31f + i * 0.19f)
                        drawLine(
                            color = Color.White,
                            start = Offset(w * 0.43f, y),
                            end = Offset(w * 0.75f, y),
                            strokeWidth = stroke,
                            cap = StrokeCap.Round,
                        )
                        val startX = w * 0.24f
                        drawLine(
                            color = Color.White,
                            start = Offset(startX, y),
                            end = Offset(startX + w * 0.055f, y + h * 0.055f),
                            strokeWidth = stroke,
                            cap = StrokeCap.Round,
                        )
                        drawLine(
                            color = Color.White,
                            start = Offset(startX + w * 0.055f, y + h * 0.055f),
                            end = Offset(startX + w * 0.15f, y - h * 0.065f),
                            strokeWidth = stroke,
                            cap = StrokeCap.Round,
                        )
                    }
                }

                FunctionItem.SETTINGS -> {
                    val center = Offset(w / 2f, h / 2f)
                    val gearColor = Color.White
                    drawCircle(
                        color = gearColor,
                        radius = w * 0.17f,
                        center = center,
                        style = Stroke(width = stroke * 1.05f),
                    )
                    drawCircle(
                        color = gearColor,
                        radius = w * 0.055f,
                        center = center,
                        style = Stroke(width = stroke * 0.75f),
                    )
                    for (i in 0 until 8) {
                        val angle = (Math.PI * 2 * i / 8).toFloat()
                        val inner = w * 0.2f
                        val outer = w * 0.32f
                        drawLine(
                            color = gearColor,
                            start = Offset(
                                center.x + kotlin.math.cos(angle) * inner,
                                center.y + kotlin.math.sin(angle) * inner,
                            ),
                            end = Offset(
                                center.x + kotlin.math.cos(angle) * outer,
                                center.y + kotlin.math.sin(angle) * outer,
                            ),
                            strokeWidth = stroke * 1.25f,
                            cap = StrokeCap.Round,
                        )
                    }
                }
            }
        }
    }
}

/** Craft AppsGlyph: four outlined rounded tiles in a 24-unit viewBox. */
@Composable
fun AppsGlyph(
    modifier: Modifier = Modifier,
    size: Dp = 20.dp,
    color: Color = Color.White,
) {
    Canvas(modifier = modifier.size(size)) {
        val unit = this.size.minDimension / 24f
        val stroke = Stroke(
            width = 2.2f * unit,
            cap = StrokeCap.Round,
            join = StrokeJoin.Round,
        )
        val tile = 7f * unit
        val radius = CornerRadius(2f * unit, 2f * unit)
        for (row in 0 until 2) {
            for (col in 0 until 2) {
                drawRoundRect(
                    color = color,
                    topLeft = Offset((3f + col * 11f) * unit, (3f + row * 11f) * unit),
                    size = Size(tile, tile),
                    cornerRadius = radius,
                    style = stroke,
                )
            }
        }
    }
}

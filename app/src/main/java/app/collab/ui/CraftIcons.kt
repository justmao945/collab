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
        FunctionItem.DOCUMENTS -> listOf(Color(0xFFD18B4C), Color(0xFFB56A37))
        FunctionItem.SETTINGS -> listOf(Color(0xFF3C9D8D), Color(0xFF287A70))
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

                FunctionItem.DOCUMENTS -> {
                    drawRoundRect(
                        color = Color.White,
                        topLeft = Offset(w * 0.29f, h * 0.21f),
                        size = Size(w * 0.42f, h * 0.58f),
                        cornerRadius = CornerRadius(w * 0.06f, w * 0.06f),
                        style = Stroke(width = stroke),
                    )
                    for (i in 0 until 3) {
                        val y = h * (0.36f + i * 0.14f)
                        drawLine(
                            color = Color.White,
                            start = Offset(w * 0.38f, y),
                            end = Offset(w * 0.62f, y),
                            strokeWidth = stroke * 0.82f,
                            cap = StrokeCap.Round,
                        )
                    }
                }

                FunctionItem.SETTINGS -> {
                    val center = Offset(w / 2f, h / 2f)
                    drawCircle(
                        color = Color.White,
                        radius = w * 0.16f,
                        center = center,
                        style = Stroke(width = stroke),
                    )
                    drawCircle(color = Color.White, radius = w * 0.052f, center = center)
                    for (i in 0 until 8) {
                        val angle = (Math.PI * 2 * i / 8).toFloat()
                        val inner = w * 0.225f
                        val outer = w * 0.3f
                        drawLine(
                            color = Color.White,
                            start = Offset(
                                center.x + kotlin.math.cos(angle) * inner,
                                center.y + kotlin.math.sin(angle) * inner,
                            ),
                            end = Offset(
                                center.x + kotlin.math.cos(angle) * outer,
                                center.y + kotlin.math.sin(angle) * outer,
                            ),
                            strokeWidth = stroke,
                            cap = StrokeCap.Round,
                        )
                    }
                }
            }
        }
    }
}

@Composable
fun FunctionGridGlyph(
    modifier: Modifier = Modifier,
    size: Dp = 20.dp,
    color: Color = Color.White,
) {
    Canvas(modifier = modifier.size(size)) {
        val dot = this.size.width * 0.28f
        val gap = this.size.width * 0.16f
        val start = (this.size.width - dot * 2 - gap) / 2f
        for (row in 0 until 2) {
            for (col in 0 until 2) {
                drawRoundRect(
                    color = color,
                    topLeft = Offset(start + col * (dot + gap), start + row * (dot + gap)),
                    size = Size(dot, dot),
                    cornerRadius = CornerRadius(dot * 0.3f, dot * 0.3f),
                )
            }
        }
    }
}

@Composable
fun StopGlyph(modifier: Modifier = Modifier, size: Dp = 18.dp, color: Color = Color.White) {
    Canvas(modifier = modifier.size(size)) {
        val inset = this.size.width * 0.14f
        drawRoundRect(
            color = color,
            topLeft = Offset(inset, inset),
            size = Size(this.size.width - inset * 2, this.size.height - inset * 2),
            cornerRadius = CornerRadius(this.size.width * 0.16f, this.size.width * 0.16f),
        )
    }
}

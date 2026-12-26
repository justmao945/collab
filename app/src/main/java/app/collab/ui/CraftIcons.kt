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

@Composable
fun CraftFunctionIcon(
    item: FunctionItem,
    modifier: Modifier = Modifier,
    size: Dp = 46.dp,
) {
    val colors = when (item) {
        FunctionItem.TASKS -> listOf(Color(0xFF1F8A70), Color(0xFF2E6FA3))
        FunctionItem.DOCUMENTS -> listOf(Color(0xFFD27A2E), Color(0xFFC1503F))
        FunctionItem.SETTINGS -> listOf(Color(0xFF6B58C9), Color(0xFF9A4DA8))
    }
    Box(
        modifier = modifier
            .size(size)
            .clip(RoundedCornerShape(14.dp))
            .background(Brush.linearGradient(colors)),
        contentAlignment = Alignment.Center,
    ) {
        Canvas(modifier = Modifier.fillMaxSize().then(Modifier)) {
            val w = this.size.width
            val h = this.size.height
            val stroke = w * 0.07f
            when (item) {
                FunctionItem.TASKS -> {
                    for (i in 0 until 3) {
                        val y = h * (0.3f + i * 0.2f)
                        drawLine(
                            color = Color.White,
                            start = Offset(w * 0.42f, y),
                            end = Offset(w * 0.76f, y),
                            strokeWidth = stroke,
                            cap = StrokeCap.Round,
                        )
                        val startX = w * 0.23f
                        drawLine(
                            color = Color.White,
                            start = Offset(startX, y),
                            end = Offset(startX + w * 0.06f, y + h * 0.06f),
                            strokeWidth = stroke,
                            cap = StrokeCap.Round,
                        )
                        drawLine(
                            color = Color.White,
                            start = Offset(startX + w * 0.06f, y + h * 0.06f),
                            end = Offset(startX + w * 0.16f, y - h * 0.07f),
                            strokeWidth = stroke,
                            cap = StrokeCap.Round,
                        )
                    }
                }

                FunctionItem.DOCUMENTS -> {
                    drawRoundRect(
                        color = Color.White,
                        topLeft = Offset(w * 0.28f, h * 0.2f),
                        size = Size(w * 0.44f, h * 0.6f),
                        cornerRadius = CornerRadius(w * 0.06f, w * 0.06f),
                        style = Stroke(width = stroke),
                    )
                    for (i in 0 until 3) {
                        val y = h * (0.36f + i * 0.14f)
                        drawLine(
                            color = Color.White,
                            start = Offset(w * 0.37f, y),
                            end = Offset(w * 0.64f, y),
                            strokeWidth = stroke * 0.85f,
                            cap = StrokeCap.Round,
                        )
                    }
                }

                FunctionItem.SETTINGS -> {
                    val center = Offset(w / 2f, h / 2f)
                    drawCircle(
                        color = Color.White,
                        radius = w * 0.17f,
                        center = center,
                        style = Stroke(width = stroke),
                    )
                    drawCircle(color = Color.White, radius = w * 0.055f, center = center)
                    for (i in 0 until 8) {
                        val angle = (Math.PI * 2 * i / 8).toFloat()
                        val inner = w * 0.23f
                        val outer = w * 0.31f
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
fun FunctionGridGlyph(modifier: Modifier = Modifier, size: Dp = 20.dp) {
    Canvas(modifier = modifier.size(size)) {
        val dot = this.size.width * 0.28f
        val gap = this.size.width * 0.16f
        val start = (this.size.width - dot * 2 - gap) / 2f
        val color = Color.White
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

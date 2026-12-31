package app.collab.ui

import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.collab.R
import app.collab.provider.ProviderCatalog
import app.collab.provider.ProviderSpec
@Composable
fun workerStatusColor(status: String): Color = when (status) {
    "running" -> MaterialTheme.colorScheme.primary
    "queued" -> MaterialTheme.colorScheme.tertiary
    "idle" -> LocalCollabColors.current.brandEnd
    "failed" -> MaterialTheme.colorScheme.error
    "interrupted" -> MaterialTheme.colorScheme.tertiary
    else -> MaterialTheme.colorScheme.onSurfaceVariant
}

@Composable
fun workerStatusLabel(status: String): String {
    val res = when (status) {
        "queued" -> R.string.worker_status_queued
        "running" -> R.string.worker_status_running
        "idle" -> R.string.worker_status_idle
        "failed" -> R.string.worker_status_failed
        "interrupted" -> R.string.worker_status_interrupted
        "cancelled" -> R.string.worker_status_cancelled
        else -> R.string.worker_status_unknown
    }
    return stringResource(res)
}


@Composable
fun CollabStatusPill(
    text: String,
    modifier: Modifier = Modifier,
    containerColor: Color = MaterialTheme.colorScheme.surfaceVariant,
    contentColor: Color = MaterialTheme.colorScheme.onSurfaceVariant,
    leadingDot: Boolean = false,
) {
    Surface(
        modifier = modifier,
        shape = CircleShape,
        color = containerColor,
        contentColor = contentColor,
        tonalElevation = 0.dp,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            if (leadingDot) {
                StatusDot(color = contentColor, size = 5.dp)
            }
            Text(
                text = text,
                style = MaterialTheme.typography.labelSmall,
                fontSize = 11.sp,
                lineHeight = 14.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
            )
        }
    }
}

@Composable
fun WorkerStatusPill(
    status: String,
    modifier: Modifier = Modifier,
) {
    val color = workerStatusColor(status)
    CollabStatusPill(
        text = workerStatusLabel(status),
        modifier = modifier,
        containerColor = color.copy(alpha = 0.14f),
        contentColor = color,
        leadingDot = true,
    )
}

@Composable
fun WorkerGlyph(
    status: String,
    modifier: Modifier = Modifier,
    size: Dp = 44.dp,
) {
    val color = workerStatusColor(status)
    Box(
        modifier = modifier
            .size(size)
            .clip(RoundedCornerShape(size * 0.3f))
            .background(color.copy(alpha = 0.14f)),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            painter = painterResource(R.drawable.ic_children),
            contentDescription = null,
            tint = color,
            modifier = Modifier.size(size * 0.52f),
        )
    }
}

@Composable
fun PulsingDots(
    color: Color,
    modifier: Modifier = Modifier,
    dotSize: Dp = 4.dp,
) {
    val transition = rememberInfiniteTransition(label = "pulsing dots")
    Row(
        modifier = modifier,
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        for (index in 0 until 3) {
            val alpha by transition.animateFloat(
                initialValue = 0.22f,
                targetValue = 1f,
                animationSpec = infiniteRepeatable(
                    animation = tween(
                        durationMillis = 1050,
                        delayMillis = index * 160,
                    ),
                    repeatMode = RepeatMode.Reverse,
                ),
                label = "pulsing dot $index",
            )
            Box(
                modifier = Modifier
                    .size(dotSize)
                    .clip(CircleShape)
                    .background(color.copy(alpha = alpha)),
            )
        }
    }
}

@Composable
fun providerAccentColor(providerId: String): Color {
    val dark = isSystemInDarkTheme()
    return when (providerId) {
        ProviderCatalog.KIMI_CODE -> if (dark) Color(0xFFE7AE50) else Color(0xFFAD6512)
        ProviderCatalog.OPENCODE_GO -> if (dark) Color(0xFFA99BFF) else Color(0xFF6A55E0)
        else -> MaterialTheme.colorScheme.primary
    }
}


@Composable
fun ProviderMark(
    provider: ProviderSpec,
    modifier: Modifier = Modifier,
    size: Dp = 44.dp,
) {
    val accent = providerAccentColor(provider.id)
    Box(
        modifier = modifier
            .size(size)
            .clip(RoundedCornerShape(size * 0.3f))
            .background(accent.copy(alpha = 0.14f)),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = provider.name.trim().firstOrNull()?.uppercaseChar()?.toString() ?: "?",
            style = MaterialTheme.typography.titleMedium,
            fontSize = (size.value * 0.34f).sp,
            fontWeight = FontWeight.Bold,
            color = accent,
        )
    }
}

@Composable
fun StatusDot(
    color: Color,
    modifier: Modifier = Modifier,
    size: Dp = 7.dp,
) {
    Box(
        modifier = modifier
            .size(size)
            .clip(CircleShape)
            .background(color),
    )
}


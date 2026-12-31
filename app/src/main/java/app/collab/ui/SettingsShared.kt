package app.collab.ui

import androidx.annotation.DrawableRes
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.collab.CollabUiState
import app.collab.R
import app.collab.provider.ProviderCatalog

internal enum class AgentSaveState { IDLE, SAVING, SAVED, ERROR }

internal fun providerPrefix(providerId: String): String = when (providerId) {
    ProviderCatalog.KIMI_CODE -> "kimi"
    ProviderCatalog.OPENCODE_GO -> "opencode"
    else -> providerId.replace('-', '_')
}

internal fun childAgentsSyncUnavailable(state: CollabUiState): Boolean {
    if (state.pairedNodes.isEmpty()) return false
    return state.pairedNodes.any { node ->
        val sync = state.syncStatusByNode[node.nodeId]
        sync == null || sync.lastError != null ||
            (sync.lastSyncedAt == 0L && !sync.syncing && !sync.connected)
    }
}

@Composable
internal fun EqualHeightColumn(
    modifier: Modifier = Modifier,
    spacing: Dp = 12.dp,
    content: @Composable () -> Unit,
) {
    Layout(modifier = modifier, content = content) { measurables, constraints ->
        val gap = spacing.roundToPx()
        val maxHeight = measurables.maxOfOrNull { it.maxIntrinsicHeight(constraints.maxWidth) } ?: 0
        val placeables = measurables.map {
            it.measure(constraints.copy(minHeight = maxHeight, maxHeight = maxHeight))
        }
        val width = placeables.maxOfOrNull { it.width } ?: constraints.minWidth
        val height = placeables.sumOf { it.height } + gap * (placeables.size - 1).coerceAtLeast(0)
        layout(width, height) {
            var y = 0
            placeables.forEach { placeable ->
                placeable.placeRelative(0, y)
                y += placeable.height + gap
            }
        }
    }
}

@Composable
internal fun SettingsScrollContent(
    modifier: Modifier = Modifier,
    spacing: Dp = 12.dp,
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(
        modifier = modifier
            .widthIn(max = 640.dp)
            .fillMaxWidth()
            .bottomBarAndImePadding()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(spacing),
        content = content,
    )
}

@Composable
internal fun SettingsPageHint(
    text: String,
    modifier: Modifier = Modifier,
) {
    Text(
        text = text,
        style = MaterialTheme.typography.bodySmall,
        fontSize = 12.sp,
        lineHeight = 18.sp,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = modifier.padding(horizontal = 4.dp),
    )
}

@Composable
internal fun SettingsNotice(
    title: String,
    message: String,
    modifier: Modifier = Modifier,
    @DrawableRes iconRes: Int = R.drawable.ic_children,
) {
    Column(
        modifier = modifier
            .widthIn(max = 340.dp)
            .padding(horizontal = 28.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(
            modifier = Modifier
                .size(52.dp)
                .clip(RoundedCornerShape(17.dp))
                .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.12f)),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                painter = painterResource(iconRes),
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(26.dp),
            )
        }
        Spacer(Modifier.height(12.dp))
        Text(
            text = title,
            style = MaterialTheme.typography.titleSmall,
            fontSize = 15.5.sp,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.onSurface,
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(6.dp))
        Text(
            text = message,
            style = MaterialTheme.typography.bodySmall,
            fontSize = 12.sp,
            lineHeight = 18.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
    }
}

@Composable
fun SettingsRow(
    title: String,
    subtitle: String?,
    @DrawableRes iconRes: Int,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    testTag: String? = null,
) {
    val iconColors = settingsIconColors(iconRes)
    Row(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = 64.dp)
            .then(if (testTag != null) Modifier.testTag(testTag) else Modifier)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .size(44.dp)
                .clip(RoundedCornerShape(14.dp))
                .background(Brush.linearGradient(iconColors)),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                painter = painterResource(iconRes),
                contentDescription = null,
                tint = Color.White,
                modifier = Modifier.size(23.dp),
            )
        }
        Spacer(Modifier.width(12.dp))
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleSmall,
                fontSize = 15.5.sp,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            if (!subtitle.isNullOrBlank()) {
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    fontSize = 11.5.sp,
                    lineHeight = 16.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        Spacer(Modifier.width(8.dp))
        Icon(
            painter = painterResource(R.drawable.ic_chevron_right),
            contentDescription = null,
            tint = LocalCollabColors.current.chevron,
            modifier = Modifier.size(18.dp),
        )
    }
}

@Composable
private fun settingsIconColors(iconRes: Int): List<Color> = when (iconRes) {
    R.drawable.ic_models -> listOf(Color(0xFF7FC4FF), Color(0xFF3D8BFD))
    R.drawable.ic_agent -> listOf(Color(0xFFB6A6FF), Color(0xFF7C65F3))
    R.drawable.ic_node -> listOf(Color(0xFF7FE0BD), Color(0xFF30AC83))
    R.drawable.ic_children -> listOf(Color(0xFF7FE0D4), Color(0xFF2CA99A))
    else -> listOf(MaterialTheme.colorScheme.primary, MaterialTheme.colorScheme.primary)
}

@Composable
internal fun AgentListCard(
    title: String,
    hint: String,
    @DrawableRes iconRes: Int,
    iconColor: Color,
    modelLine: String,
    meta: String,
    ready: Boolean,
    onClick: (() -> Unit)?,
    testTag: String,
    modifier: Modifier = Modifier,
    readyLabel: String = stringResource(R.string.provider_api_key_saved_state),
    notReadyLabel: String = stringResource(R.string.provider_api_key_missing_state),
    statusText: String? = null,
    neutralStatus: Boolean = false,
    hintMaxLines: Int = 1,
    metaMaxLines: Int = 2,
    badge: String? = null,
) {
    QuietCard(modifier = modifier) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .then(
                    if (onClick != null) {
                        Modifier.clickable(role = Role.Button, onClick = onClick)
                    } else {
                        Modifier
                    },
                )
                .testTag(testTag)
                .padding(start = 14.dp, end = 12.dp, top = 13.dp, bottom = 13.dp),
            verticalAlignment = Alignment.Top,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(40.dp)
                    .clip(RoundedCornerShape(13.dp))
                    .background(iconColor.copy(alpha = 0.13f)),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    painter = painterResource(iconRes),
                    contentDescription = null,
                    tint = iconColor,
                    modifier = Modifier.size(22.dp),
                )
            }
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(3.dp),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = title,
                        style = MaterialTheme.typography.titleSmall,
                        fontSize = 15.5.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    if (hint.isNotBlank()) {
                        Text(
                            text = hint,
                            style = MaterialTheme.typography.bodySmall,
                            fontSize = 11.5.sp,
                            lineHeight = 15.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.weight(1f, fill = false),
                            maxLines = hintMaxLines,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = modelLine,
                        style = MaterialTheme.typography.bodyMedium,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    if (!badge.isNullOrBlank()) {
                        NodeBadge(label = badge)
                    }
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(7.dp),
                ) {
                    Text(
                        text = meta,
                        style = MaterialTheme.typography.bodySmall,
                        fontSize = 11.5.sp,
                        lineHeight = 16.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.weight(1f),
                        maxLines = metaMaxLines,
                        overflow = TextOverflow.Ellipsis,
                    )
                    CollabStatusPill(
                        text = statusText ?: if (ready) readyLabel else notReadyLabel,
                        containerColor = if (!neutralStatus && ready) {
                            MaterialTheme.colorScheme.primary.copy(alpha = 0.12f)
                        } else {
                            MaterialTheme.colorScheme.surfaceVariant
                        },
                        contentColor = if (!neutralStatus && ready) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                    )
                }
            }
            if (onClick != null) {
                Icon(
                    painter = painterResource(R.drawable.ic_chevron_right),
                    contentDescription = null,
                    tint = LocalCollabColors.current.chevron,
                    modifier = Modifier
                        .size(18.dp)
                        .align(Alignment.CenterVertically),
                )
            }
        }
    }
}

internal val directorToolSpecs: List<Pair<String, Int>> = listOf(
    "todo" to R.string.agent_tool_todo,
    "web_search" to R.string.agent_tool_web_search,
    "fetch" to R.string.agent_tool_fetch,
    "project_list" to R.string.agent_tool_project_list,
    "project_read" to R.string.agent_tool_project_read,
    "agent_list" to R.string.agent_tool_agent_list,
    "task" to R.string.agent_tool_task,
    "task_status" to R.string.agent_tool_task_status,
    "task_wait" to R.string.agent_tool_task_wait,
    "task_steer" to R.string.agent_tool_task_steer,
    "task_cancel" to R.string.agent_tool_task_cancel,
    "task_list" to R.string.agent_tool_task_list,
    "project_grep" to R.string.agent_tool_project_grep,
    "project_glob" to R.string.agent_tool_project_glob,
    "memory_write" to R.string.director_memory_tool_write,
    "memory_list" to R.string.director_memory_tool_list,
    "memory_forget" to R.string.director_memory_tool_forget,
    "schedule_add" to R.string.schedule_tool_add,
    "schedule_list" to R.string.schedule_tool_list,
    "schedule_cancel" to R.string.schedule_tool_cancel,
)

internal fun contextWindowText(tokens: Long): String = when {
    tokens >= 1_000_000L && tokens % 1_000_000L == 0L -> "${tokens / 1_000_000L}M"
    tokens >= 1024L && tokens % (1024L * 1024L) == 0L -> "${tokens / (1024L * 1024L)}M"
    tokens >= 1024L && tokens % 1024L == 0L -> "${tokens / 1024L}K"
    else -> tokens.toString()
}

@Composable
internal fun AgentAutoSaveRow(
    state: AgentSaveState,
    onRetry: () -> Unit,
    modifier: Modifier = Modifier,
) {
    if (state != AgentSaveState.ERROR) return
    Row(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = 24.dp)
            .testTag("agent_autosave_error"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text(
            text = stringResource(R.string.agent_save_failed),
            style = MaterialTheme.typography.bodySmall,
            fontSize = 11.5.sp,
            color = MaterialTheme.colorScheme.error,
            modifier = Modifier.weight(1f),
        )
        TextButton(
            onClick = onRetry,
            modifier = Modifier
                .heightIn(min = 44.dp)
                .testTag("agent_autosave_retry"),
            contentPadding = PaddingValues(horizontal = 6.dp),
        ) {
            Text(
                text = stringResource(R.string.agent_retry),
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.primary,
                fontWeight = FontWeight.SemiBold,
            )
        }
    }
}

@Composable
fun effortLabel(effort: String): String {
    val res = when (effort) {
        "low" -> R.string.effort_low
        "high" -> R.string.effort_high
        "max" -> R.string.effort_max
        else -> null
    }
    return if (res != null) stringResource(res) else effort
}

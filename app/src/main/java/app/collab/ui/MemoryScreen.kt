package app.collab.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.collab.CollabUiState
import app.collab.CollabViewModel
import app.collab.R
import app.collab.data.MemoryEntry
import app.collab.data.MemoryStore

@Composable
fun MemoryScreen(
    state: CollabUiState,
    viewModel: CollabViewModel,
) {
    val memory = state.memory
    val projects = memory.projects.toSortedMap()
    val total = memory.global.size + projects.values.sumOf { it.size }
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .testTag("memory_screen"),
    ) {
        CollabBackBar(
            title = stringResource(R.string.director_memory_section),
            onBack = { viewModel.back() },
        )
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
        ) {
            LazyColumn(
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .widthIn(max = 720.dp)
                    .fillMaxSize()
                    .bottomBarAndImePadding()
                    .testTag("memory_list"),
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                item(key = "memory_header") {
                    Text(
                        text = stringResource(R.string.memory_total_count, total),
                        style = MaterialTheme.typography.labelMedium,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier
                            .padding(horizontal = 4.dp, vertical = 2.dp)
                            .testTag("memory_total"),
                    )
                }
                if (total == 0) {
                    item(key = "memory_empty") {
                        Text(
                            text = stringResource(R.string.memory_empty),
                            style = MaterialTheme.typography.bodySmall,
                            fontSize = 12.5.sp,
                            lineHeight = 19.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 4.dp, vertical = 20.dp)
                                .testTag("memory_empty"),
                        )
                    }
                } else {
                    if (memory.global.isNotEmpty()) {
                        item(key = "scope_global") {
                            MemoryScopeHeader(
                                label = stringResource(R.string.director_memory_global),
                                count = memory.global.size,
                                tag = "global",
                            )
                        }
                        items(
                            items = memory.global,
                            key = { "global:${it.key}" },
                        ) { entry ->
                            MemoryEntryCard(
                                scopeTag = "global",
                                entry = entry,
                                onDelete = { viewModel.deleteMemory(null, entry.key) },
                            )
                        }
                    }
                    for ((projectId, entries) in projects) {
                        item(key = "scope_$projectId") {
                            MemoryScopeHeader(
                                label = stringResource(R.string.director_memory_project, projectId),
                                count = entries.size,
                                tag = projectId,
                            )
                        }
                        items(
                            items = entries,
                            key = { "$projectId:${it.key}" },
                        ) { entry ->
                            MemoryEntryCard(
                                scopeTag = projectId,
                                entry = entry,
                                onDelete = { viewModel.deleteMemory(projectId, entry.key) },
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun MemoryScopeHeader(label: String, count: Int, tag: String) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 4.dp, end = 4.dp, top = 6.dp)
            .testTag("memory_scope_$tag"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            fontSize = 12.sp,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier.weight(1f),
        )
        Text(
            text = stringResource(R.string.director_memory_count, count),
            style = MaterialTheme.typography.labelSmall,
            fontSize = 11.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun MemoryEntryCard(
    scopeTag: String,
    entry: MemoryEntry,
    onDelete: () -> Unit,
) {
    var expanded by rememberSaveable(scopeTag, entry.key) { mutableStateOf(false) }
    val deleteDescription = stringResource(
        R.string.director_memory_delete_description,
        entry.key,
    )
    GlassCard(
        spec = GlassSpec.card(isSystemInDarkTheme()),
        shape = RoundedCornerShape(18.dp),
        modifier = Modifier
            .fillMaxWidth()
            .testTag("memory_entry_${scopeTag}_${entry.key}"),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    text = entry.key,
                    style = MaterialTheme.typography.labelMedium,
                    fontSize = 12.5.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                IconButton(
                    onClick = onDelete,
                    modifier = Modifier
                        .size(40.dp)
                        .testTag("memory_delete_${scopeTag}_${entry.key}"),
                ) {
                    Icon(
                        imageVector = Icons.Default.Delete,
                        contentDescription = deleteDescription,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(18.dp),
                    )
                }
            }
            Text(
                text = entry.value,
                style = MaterialTheme.typography.bodySmall,
                fontSize = 11.5.sp,
                lineHeight = 16.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = if (expanded) Int.MAX_VALUE else 4,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(role = Role.Button) { expanded = !expanded }
                    .testTag("memory_value_${scopeTag}_${entry.key}"),
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                MemoryChip(
                    text = stringResource(memorySourceLabelRes(entry.source)),
                    tag = "memory_source_${scopeTag}_${entry.key}",
                    sourceAccent = true,
                )
                MemoryChip(entry.kind)
                MemoryChip(stringResource(R.string.memory_importance, entry.importance))
                MemoryChip(relativeTimeLabel(entry.updatedAt))
            }
        }
    }
}

private fun memorySourceLabelRes(source: String): Int = when (source) {
    MemoryStore.SOURCE_AUTO -> R.string.memory_source_auto
    MemoryStore.SOURCE_ASSISTANT -> R.string.memory_source_assistant
    else -> R.string.memory_source_manual
}

@Composable
private fun MemoryChip(
    text: String,
    tag: String? = null,
    sourceAccent: Boolean = false,
) {
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(8.dp))
            .background(
                if (sourceAccent) {
                    MaterialTheme.colorScheme.primary.copy(alpha = 0.12f)
                } else {
                    MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.7f)
                },
            )
            .padding(horizontal = 6.dp, vertical = 2.dp),
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelSmall,
            fontSize = 10.5.sp,
            fontWeight = FontWeight.Medium,
            color = if (sourceAccent) {
                MaterialTheme.colorScheme.primary
            } else {
                MaterialTheme.colorScheme.onSurfaceVariant
            },
            maxLines = 1,
            modifier = if (tag != null) Modifier.testTag(tag) else Modifier,
        )
    }
}

@Composable
private fun relativeTimeLabel(updatedAt: Long): String {
    val now = remember { System.currentTimeMillis() }
    val elapsed = (now - updatedAt).coerceAtLeast(0L)
    val minutes = elapsed / 60_000L
    return when {
        minutes < 1L -> stringResource(R.string.memory_time_just_now)
        minutes < 60L -> stringResource(R.string.memory_time_minutes, minutes.toInt())
        minutes < 24L * 60L -> stringResource(R.string.memory_time_hours, (minutes / 60L).toInt())
        else -> stringResource(R.string.memory_time_days, (minutes / (24L * 60L)).toInt())
    }
}

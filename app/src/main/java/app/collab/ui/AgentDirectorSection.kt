package app.collab.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.collab.R
import app.collab.data.MemoryData
import app.collab.data.MemoryEntry

@Composable
internal fun DirectorMemorySection(
    memory: MemoryData,
    onDelete: (String?, String) -> Unit,
) {
    SectionTitle(stringResource(R.string.director_memory_section))
    QuietCard {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 8.dp)
                .testTag("director_memory_section"),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                text = stringResource(R.string.director_memory_hint),
                style = MaterialTheme.typography.bodySmall,
                fontSize = 11.5.sp,
                lineHeight = 16.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(bottom = 4.dp),
            )
            val projects = memory.projects.toSortedMap()
            if (memory.global.isEmpty() && projects.isEmpty()) {
                Text(
                    text = stringResource(R.string.director_memory_empty),
                    style = MaterialTheme.typography.bodySmall,
                    fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                MemoryScopeBlock(
                    scopeLabel = stringResource(R.string.director_memory_global),
                    tag = "global",
                    entries = memory.global,
                    onDelete = { key -> onDelete(null, key) },
                )
                for ((projectId, entries) in projects) {
                    Hairline()
                    MemoryScopeBlock(
                        scopeLabel = stringResource(R.string.director_memory_project, projectId),
                        tag = projectId,
                        entries = entries,
                        onDelete = { key -> onDelete(projectId, key) },
                    )
                }
            }
        }
    }
}

@Composable
private fun MemoryScopeBlock(
    scopeLabel: String,
    tag: String,
    entries: List<MemoryEntry>,
    onDelete: (String) -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("memory_scope_$tag"),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(
                text = scopeLabel,
                style = MaterialTheme.typography.labelMedium,
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.weight(1f),
            )
            Text(
                text = stringResource(R.string.director_memory_count, entries.size),
                style = MaterialTheme.typography.labelSmall,
                fontSize = 11.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        for (entry in entries) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("memory_entry_${tag}_${entry.key}"),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = entry.key,
                        style = MaterialTheme.typography.bodySmall,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = entry.value,
                        style = MaterialTheme.typography.bodySmall,
                        fontSize = 11.5.sp,
                        lineHeight = 16.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                val deleteDescription = stringResource(
                    R.string.director_memory_delete_description,
                    entry.key,
                )
                IconButton(
                    onClick = { onDelete(entry.key) },
                    modifier = Modifier
                        .size(40.dp)
                        .testTag("memory_delete_${tag}_${entry.key}"),
                ) {
                    Icon(
                        imageVector = Icons.Default.Delete,
                        contentDescription = deleteDescription,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(18.dp),
                    )
                }
            }
        }
    }
}

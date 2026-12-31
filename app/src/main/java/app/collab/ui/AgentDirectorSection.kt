package app.collab.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.collab.R
import app.collab.data.MemoryData
import app.collab.data.MemoryEntry
import app.collab.model.MAX_TOKEN_BUDGET
import app.collab.model.MIN_TOKEN_BUDGET
import java.text.NumberFormat

@Composable
internal fun DirectorApprovalBudgetSection(
    autoApprove: Boolean,
    tokenBudget: Int,
    onToggleAutoApprove: (Boolean) -> Unit,
    onSaveBudget: (Int) -> Unit,
) {
    val focusManager = LocalFocusManager.current
    val formatter = remember { NumberFormat.getIntegerInstance() }
    var budgetText by rememberSaveable { mutableStateOf(tokenBudget.toString()) }
    LaunchedEffect(tokenBudget) {
        if (budgetText.trim().toIntOrNull() != tokenBudget) budgetText = tokenBudget.toString()
    }
    val parsed = budgetText.trim().toIntOrNull()
    val valid = parsed != null && parsed in MIN_TOKEN_BUDGET..MAX_TOKEN_BUDGET
    SectionTitle(stringResource(R.string.approval_auto_title))
    QuietCard {
        Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp)) {
            val autoDescription = stringResource(R.string.approval_auto_description)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 52.dp)
                    .padding(vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Text(
                        text = stringResource(R.string.approval_auto_title),
                        style = MaterialTheme.typography.titleSmall,
                        fontSize = 13.5.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Text(
                        text = stringResource(R.string.approval_auto_hint),
                        style = MaterialTheme.typography.bodySmall,
                        fontSize = 11.5.sp,
                        lineHeight = 16.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(
                    checked = autoApprove,
                    onCheckedChange = onToggleAutoApprove,
                    modifier = Modifier
                        .testTag("agent_auto_approve_switch")
                        .semantics { contentDescription = autoDescription },
                )
            }
            Hairline()
            Column(
                modifier = Modifier.padding(vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                Text(
                    text = stringResource(R.string.director_budget_title),
                    style = MaterialTheme.typography.titleSmall,
                    fontSize = 13.5.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Text(
                    text = stringResource(
                        R.string.director_budget_current,
                        formatter.format(tokenBudget),
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.testTag("agent_token_budget_text"),
                )
                Text(
                    text = if (valid) {
                        stringResource(R.string.director_budget_hint)
                    } else {
                        stringResource(R.string.director_budget_invalid)
                    },
                    style = MaterialTheme.typography.bodySmall,
                    fontSize = 11.5.sp,
                    lineHeight = 16.sp,
                    color = if (valid) {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    } else {
                        MaterialTheme.colorScheme.error
                    },
                )
                Surface(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp)
                        .testTag("agent_token_budget_field"),
                    shape = CollabFieldShape,
                    color = MaterialTheme.colorScheme.surface,
                    border = BorderStroke(
                        1.dp,
                        if (valid) {
                            MaterialTheme.colorScheme.outlineVariant
                        } else {
                            MaterialTheme.colorScheme.error
                        },
                    ),
                    tonalElevation = 0.dp,
                ) {
                    BasicTextField(
                        value = budgetText,
                        onValueChange = { raw ->
                            val filtered = raw.filter { it.isDigit() }.take(7)
                            budgetText = filtered
                            val next = filtered.toIntOrNull()
                            if (next != null && next in MIN_TOKEN_BUDGET..MAX_TOKEN_BUDGET &&
                                next != tokenBudget
                            ) {
                                onSaveBudget(next)
                            }
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 14.dp, vertical = 12.dp)
                            .testTag("agent_token_budget_input"),
                        singleLine = true,
                        textStyle = TextStyle(
                            fontSize = 15.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onSurface,
                        ),
                        cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                        keyboardOptions = KeyboardOptions(
                            keyboardType = KeyboardType.Number,
                            imeAction = ImeAction.Done,
                        ),
                        keyboardActions = androidx.compose.foundation.text.KeyboardActions(
                            onDone = { focusManager.clearFocus() },
                        ),
                    )
                }
            }
        }
    }
}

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

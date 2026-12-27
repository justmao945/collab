package app.collab.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.collab.CollabUiState
import app.collab.CollabViewModel
import app.collab.R
import app.collab.model.NodeAgentDetail

/** Read-only detail for one built-in child agent fetched from the paired Node on entry. */
@Composable
fun ChildAgentDetailScreen(
    agentId: String,
    state: CollabUiState,
    viewModel: CollabViewModel,
) {
    val detail = state.childAgentDetail
    Column(
        modifier = Modifier
            .fillMaxSize()
            .testTag("settings_child_agent_detail_screen"),
    ) {
        CollabBackBar(
            title = detail?.name?.takeIf { it.isNotBlank() } ?: agentId,
            onBack = { viewModel.back() },
        )
        SettingsScrollContent(
            modifier = Modifier
                .weight(1f)
                .align(Alignment.CenterHorizontally)
                .fillMaxWidth(),
        ) {
            when {
                state.childAgentDetailLoading -> Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 180.dp)
                        .testTag("child_agent_detail_loading"),
                    contentAlignment = Alignment.Center,
                ) {
                    CircularProgressIndicator(
                        modifier = Modifier.testTag("child_agent_detail_progress"),
                        strokeWidth = 2.5.dp,
                    )
                }
                state.childAgentDetailError != null -> {
                    SettingsNotice(
                        title = stringResource(R.string.child_agent_detail_unavailable_title),
                        message = state.childAgentDetailError.asString(),
                        modifier = Modifier.testTag("child_agent_detail_error"),
                    )
                    CollabPrimaryButton(
                        text = stringResource(R.string.agent_retry),
                        onClick = { viewModel.loadChildAgentDetail(agentId) },
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("child_agent_detail_retry"),
                    )
                }
                detail != null -> ChildAgentDetailContent(detail)
                else -> SettingsNotice(
                    title = stringResource(R.string.child_agent_detail_unavailable_title),
                    message = stringResource(R.string.child_agent_not_found),
                    modifier = Modifier.testTag("child_agent_detail_error"),
                )
            }
        }
    }
}

@Composable
private fun ChildAgentDetailContent(detail: NodeAgentDetail) {
    val model = listOf(detail.modelName, detail.modelAlias)
        .filter { it.isNotBlank() }
        .distinct()
        .joinToString(" · ")
        .ifBlank { stringResource(R.string.worker_none) }
    val meta = buildList {
        detail.provider.takeIf { it.isNotBlank() }?.let(::add)
        detail.effort.takeIf { it.isNotBlank() }?.let {
            add("${stringResource(R.string.agent_effort_label)} ${effortLabel(it)}")
        }
        if (detail.revision > 0) add(stringResource(R.string.agent_revision, detail.revision))
        if (detail.contextWindow > 0) {
            add(
                stringResource(
                    R.string.agent_context_window,
                    contextWindowText(detail.contextWindow.toLong()),
                ),
            )
        }
    }.joinToString(" · ").ifBlank { stringResource(R.string.worker_none) }
    AgentListCard(
        title = detail.name.ifBlank { detail.id },
        hint = detail.description.ifBlank { stringResource(R.string.worker_none) },
        iconRes = R.drawable.ic_children,
        iconColor = workerStatusColor("idle"),
        modelLine = model,
        meta = meta,
        ready = true,
        statusText = detail.id,
        neutralStatus = true,
        onClick = null,
        testTag = "child_agent_detail_summary",
        hintMaxLines = 4,
        metaMaxLines = 3,
    )
    CollapsibleReadOnlySection(
        title = stringResource(R.string.child_agent_detail_prompt_title),
        toggleTag = "child_agent_prompt_toggle",
        expanded = false,
        headerDetail = stringResource(R.string.agent_prompt_readonly_note),
    ) {
        Text(
            text = detail.prompt.ifBlank { stringResource(R.string.worker_none) },
            style = MaterialTheme.typography.bodySmall,
            fontFamily = FontFamily.Monospace,
            fontSize = 12.sp,
            lineHeight = 18.sp,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier
                .fillMaxWidth()
                .testTag("child_agent_prompt_text"),
        )
    }
    val toolsCount = stringResource(R.string.agent_tools_count, detail.tools.size)
    CollapsibleReadOnlySection(
        title = stringResource(R.string.child_agent_detail_tools_title),
        toggleTag = "child_agent_tools_toggle",
        expanded = false,
        headerDetail = toolsCount,
    ) {
        if (detail.tools.isEmpty()) {
            Text(
                text = stringResource(R.string.worker_none),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        } else {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                detail.tools.forEach { tool ->
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            text = tool.name,
                            style = MaterialTheme.typography.labelMedium,
                            fontFamily = FontFamily.Monospace,
                            fontSize = 11.5.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        Text(
                            text = tool.description,
                            style = MaterialTheme.typography.bodySmall,
                            fontSize = 11.5.sp,
                            lineHeight = 16.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun CollapsibleReadOnlySection(
    title: String,
    toggleTag: String,
    expanded: Boolean,
    headerDetail: String,
    content: @Composable () -> Unit,
) {
    var open by rememberSaveable(toggleTag) { mutableStateOf(expanded) }
    QuietCard {
        Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp)) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp)
                    .testTag(toggleTag)
                    .clickable(role = Role.Button) { open = !open }
                    .padding(vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleSmall,
                    fontSize = 13.5.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.weight(1f),
                )
                Text(
                    text = headerDetail,
                    style = MaterialTheme.typography.bodySmall,
                    fontSize = 11.5.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.widthIn(max = 180.dp),
                )
                Text(
                    text = if (open) "−" else "+",
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (open) {
                Column(
                    modifier = Modifier.padding(bottom = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    content()
                }
            }
        }
    }
}

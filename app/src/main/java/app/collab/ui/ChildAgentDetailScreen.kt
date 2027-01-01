package app.collab.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.collab.AppRoute
import app.collab.CollabUiState
import app.collab.CollabViewModel
import app.collab.R
import app.collab.model.ChildAgentExecutorIds
import app.collab.model.ChildAgentTier
import app.collab.model.ChildTierModelOverrides
import app.collab.model.ContextUsage
import app.collab.model.DEFAULT_THRESHOLD_PERCENT
import app.collab.model.MAX_THRESHOLD_PERCENT
import app.collab.model.MIN_THRESHOLD_PERCENT
import app.collab.model.NodeAgentDetail
import app.collab.model.isResolvedModelName
import app.collab.provider.ProviderCatalog
import app.collab.saveBuiltinTierModelOverride
import java.text.NumberFormat

/** Read-only detail for one child agent fetched from the paired Node on entry. */
@Composable
fun ChildAgentDetailScreen(
    agentId: String,
    state: CollabUiState,
    viewModel: CollabViewModel,
    nodeId: String? = null,
) {
    val detail = state.childAgentDetail
    val nodeLabel = state.nodeLabel(nodeId)
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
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
            if (!nodeLabel.isNullOrBlank()) {
                NodeBadge(
                    label = nodeLabel,
                    modifier = Modifier.testTag("child_agent_detail_node_badge"),
                )
            }
            when {
                detail != null -> ChildAgentDetailContent(detail, state, viewModel, nodeId)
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
                        onClick = { viewModel.loadChildAgentDetail(agentId, nodeId) },
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("child_agent_detail_retry"),
                    )
                }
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
private fun ChildAgentDetailContent(
    detail: NodeAgentDetail,
    state: CollabUiState,
    viewModel: CollabViewModel,
    nodeId: String?,
) {
    if (ChildAgentExecutorIds.resolve(detail.executor, detail.id) == ChildAgentExecutorIds.OMP) {
        OmpChildAgentDetailContent(detail)
    } else {
        BuiltinChildAgentDetailContent(detail, state, viewModel, nodeId)
    }
}

/** Clamped compaction threshold reported by a Node agent detail; DTO default is 50%. */
internal fun childAgentThresholdPercent(reported: Int?): Int =
    (reported ?: DEFAULT_THRESHOLD_PERCENT)
        .coerceIn(MIN_THRESHOLD_PERCENT, MAX_THRESHOLD_PERCENT)

/** Trigger tokens for a child agent's context window at [thresholdPercent] (clamped 10..95). */
internal fun childAgentTriggerTokens(contextWindow: Int, thresholdPercent: Int): Long =
    contextWindow.coerceAtLeast(0).toLong() * childAgentThresholdPercent(thresholdPercent) / 100

@Composable
private fun BuiltinChildAgentDetailContent(
    detail: NodeAgentDetail,
    state: CollabUiState,
    viewModel: CollabViewModel,
    nodeId: String?,
) {
    // The Node reports its configurable compaction threshold; older/omp payloads omit it and
    // decode to the 50% default. Display clamps it to the phone-local 10..95 range.
    val thresholdPercent = childAgentThresholdPercent(detail.contextThresholdPercent)
    val triggerTokens = childAgentTriggerTokens(detail.contextWindow, thresholdPercent)
    val tokenFormatter = remember { NumberFormat.getIntegerInstance() }
    val tierId = ChildAgentTier.resolve(detail.tier, detail.id)?.id ?: detail.id
    val effective = ChildTierModelOverrides.resolveEffective(
        tierId = tierId,
        nodeModelName = detail.modelName,
        nodeModelId = detail.modelId,
        nodeProvider = detail.provider,
        nodeEffort = detail.effort,
        overrides = state.builtinTierModelOverrides,
    )
    val override = effective.override
    val overrideSpec = ChildTierModelOverrides.modelSpec(override)
    val provider = overrideSpec?.let { ProviderCatalog.require(it.providerId) }
        ?: ProviderCatalog.resolve(detail.provider)
    val providerLabel = overrideSpec?.let { ProviderCatalog.require(it.providerId).name }
        ?: ProviderCatalog.find(detail.provider)?.name
        ?: detail.provider.ifBlank { stringResource(R.string.worker_none) }
    val modelName = overrideSpec?.name
        ?: listOf(detail.modelName, detail.modelAlias, detail.modelId)
            .firstOrNull { it.isNotBlank() }
        ?: stringResource(R.string.worker_none)
    val contextWindowTokens = overrideSpec?.contextWindowTokens
        ?: detail.contextWindow.takeIf { it > 0 }?.toLong()
    val effectiveEffort = effective.effort

    SettingsPageHint(detail.description.ifBlank { stringResource(R.string.worker_none) })

    SectionTitle(stringResource(R.string.settings_agent_route_section))
    AgentModelSummaryCard(
        provider = provider,
        providerLabel = providerLabel,
        modelName = modelName,
        contextWindowTokens = contextWindowTokens,
        statusText = stringResource(
            if (override != null) R.string.child_agent_model_customized
            else R.string.child_agent_model_choose,
        ),
        statusHighlighted = override != null,
        statusTag = "child_agent_status",
        contentTag = "child_agent_detail_summary",
        onClick = {
            viewModel.navigate(AppRoute.ChildAgentTierModel(tierId, nodeId))
        },
    )

    AgentPreferencesCard(
        effortContent = {
            AgentPreferenceHeader(
                title = stringResource(R.string.agent_effort_label),
                hint = stringResource(R.string.child_agent_effort_override_hint),
            )
            SegmentedChoice(
                options = ProviderCatalog.EFFORTS.map { it to effortLabel(it) },
                selected = effectiveEffort.takeIf { it in ProviderCatalog.EFFORTS },
                onSelect = { selectedEffort ->
                    viewModel.saveBuiltinTierModelOverride(
                        tierId = tierId,
                        modelId = ChildTierModelOverrides.effortSelectionModelId(
                            detailModelId = detail.modelId,
                            tierId = tierId,
                            override = override,
                        ),
                        effort = selectedEffort,
                    )
                },
                tagPrefix = "child_agent_effort",
            )
        },
        thresholdContent = {
            AgentPreferenceHeader(
                title = stringResource(R.string.agent_threshold_title),
                hint = stringResource(
                    R.string.agent_threshold_hint,
                    thresholdPercent,
                    tokenFormatter.format(triggerTokens),
                ),
                titleTag = "child_agent_threshold_label",
            )
            Text(
                text = stringResource(R.string.agent_threshold_hint_child, thresholdPercent),
                style = MaterialTheme.typography.bodySmall,
                fontSize = 11.5.sp,
                lineHeight = 16.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            ReadOnlyPreferenceValue(
                text = "$thresholdPercent%",
                valueTag = "child_agent_threshold_value",
            )
        },
    )

    if (override != null) {
        OutlinedButton(
            onClick = { viewModel.saveBuiltinTierModelOverride(tierId, null, null) },
            modifier = Modifier
                .fillMaxWidth()
                .testTag("child_agent_reset_model_override"),
        ) {
            Text(text = stringResource(R.string.child_agent_reset_model_override))
        }
    }

    AgentContextCard(
        prompt = detail.prompt.ifBlank { stringResource(R.string.worker_none) },
        tools = detail.tools.map { tool ->
            AgentContextTool(
                name = tool.name,
                summary = tool.description,
                actions = emptyList(),
                params = emptyList(),
            )
        },
        tagPrefix = "child_agent",
    )
}

/** omp detail: description plus the role/model/thinking/context the Node reports; never prompt or tools. */
@Composable
private fun OmpChildAgentDetailContent(detail: NodeAgentDetail) {
    val roleText = detail.role.ifBlank { stringResource(R.string.child_agent_default) }
    val modelName = detail.modelName.trim()
    val providerLabel = detail.provider.trim().let { provider ->
        ProviderCatalog.find(provider)?.name ?: provider
    }
    val modelText = if (isResolvedModelName(modelName)) {
        if (providerLabel.isEmpty()) modelName else "$providerLabel · $modelName"
    } else {
        modelName.ifEmpty { stringResource(R.string.child_agent_default) }
    }
    val effortText = detail.effort.trim().takeIf { it.isNotEmpty() }?.let { effortLabel(it) }
    val contextText = detail.contextWindow.takeIf { it > 0 }
        ?.let { ContextUsage.formatTokens(it.toLong()) }

    SettingsPageHint(detail.description.ifBlank { stringResource(R.string.worker_none) })

    SectionTitle(stringResource(R.string.settings_agent_preferences_section))
    QuietCard {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            OmpDetailRow(
                label = stringResource(R.string.child_agent_role_label),
                hint = stringResource(R.string.child_agent_role_hint),
                value = roleText,
                valueTag = "child_agent_role_value",
            )
            OmpDetailRow(
                label = stringResource(R.string.settings_agent_route_section),
                value = modelText,
                valueTag = "child_agent_model_value",
            )
            if (effortText != null) {
                OmpDetailRow(
                    label = stringResource(R.string.agent_effort_label),
                    value = effortText,
                    valueTag = "child_agent_thinking_value",
                )
            }
            if (contextText != null) {
                OmpDetailRow(
                    label = stringResource(R.string.child_agent_context_window_label),
                    value = contextText,
                    valueTag = "child_agent_context_window_value",
                )
            }
        }
    }
}

@Composable
private fun OmpDetailRow(
    label: String,
    value: String,
    valueTag: String,
    hint: String? = null,
) {
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
            Text(
                text = label,
                style = MaterialTheme.typography.titleSmall,
                fontSize = 15.sp,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface,
            )
            if (!hint.isNullOrBlank()) {
                Text(
                    text = hint,
                    style = MaterialTheme.typography.bodySmall,
                    fontSize = 11.5.sp,
                    lineHeight = 16.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        ReadOnlyPreferenceValue(
            text = value,
            valueTag = valueTag,
        )
    }
}

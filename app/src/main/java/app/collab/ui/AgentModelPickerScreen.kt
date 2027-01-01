package app.collab.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.collab.AppRoute
import app.collab.CollabUiState
import app.collab.CollabViewModel
import app.collab.R
import app.collab.loadNodeProvidersForModelPicker
import app.collab.model.ChildAgentExecutorIds
import app.collab.model.ChildAgentTier
import app.collab.model.ChildTierModelOverride
import app.collab.model.ChildTierModelOverrides
import app.collab.model.NodeAgentItem
import app.collab.provider.ModelCatalog
import app.collab.provider.ModelSpec
import app.collab.provider.ProviderCatalog
import app.collab.saveBuiltinTierModelOverride
import app.collab.saveScheduledAgentModel

sealed interface ModelPickerTarget {
    data object Director : ModelPickerTarget
    data object ScheduledTask : ModelPickerTarget
    data class ChildTier(val tierId: String, val nodeId: String? = null) : ModelPickerTarget
}

internal fun childTierAgentItem(
    state: CollabUiState,
    tierId: String,
    nodeId: String?,
): NodeAgentItem? {
    val tier = ChildAgentTier.fromId(tierId) ?: return null
    val wantedNode = nodeId?.trim().orEmpty()
    return state.agents.firstOrNull { item ->
        (wantedNode.isEmpty() || item.nodeId == wantedNode) &&
            ChildAgentExecutorIds.resolve(item.agent.executor, item.id) == ChildAgentExecutorIds.BUILTIN &&
            ChildAgentTier.resolve(item.agent.tier, item.id) == tier
    }
}

internal fun childTierModelFor(
    override: ChildTierModelOverride?,
    item: NodeAgentItem?,
    tierId: String,
): ModelSpec {
    val overrideSpec = ChildTierModelOverrides.modelSpec(
        ChildTierModelOverrides.validOverride(override),
    )
    if (overrideSpec != null) return overrideSpec
    val itemModel = item?.let {
        ModelCatalog.find(it.agent.provider, it.agent.modelId)
            ?: ModelCatalog.models.firstOrNull { model -> model.modelId == it.agent.modelId.trim() }
    }
    return itemModel
        ?: ModelCatalog.models.firstOrNull {
            it.modelId == ChildTierModelOverrides.tierDefaultModelId(tierId)
        }
        ?: ModelCatalog.default
}

@Composable
fun AgentModelPickerScreen(
    state: CollabUiState,
    viewModel: CollabViewModel,
    target: ModelPickerTarget = ModelPickerTarget.Director,
) {
    val childTierTarget = target as? ModelPickerTarget.ChildTier
    val childOverride = childTierTarget?.let {
        ChildTierModelOverrides.effectiveOverrideFor(it.tierId, state.builtinTierModelOverrides)
    }
    val childAgent = childTierTarget?.let { childTierAgentItem(state, it.tierId, it.nodeId) }
    val childModel = childTierTarget?.let { childTierModelFor(childOverride, childAgent, it.tierId) }
    val selectedModelKey = when (target) {
        ModelPickerTarget.Director -> state.agentSettings.model.key
        ModelPickerTarget.ScheduledTask -> state.scheduledAgentModel.resolvedModel().key
        is ModelPickerTarget.ChildTier -> childModel?.key ?: ModelCatalog.default.key
    }
    val currentEffort = when (target) {
        ModelPickerTarget.Director -> state.agentSettings.effort
        ModelPickerTarget.ScheduledTask -> state.scheduledAgentModel.effort
        is ModelPickerTarget.ChildTier -> childOverride?.effort
            ?: childAgent?.agent?.effort?.takeIf { effort ->
                effort in (childModel ?: ModelCatalog.default).efforts
            }
            ?: (childModel ?: ModelCatalog.default).defaultEffort
    }
    val targetTitleRes = when (target) {
        ModelPickerTarget.Director -> R.string.settings_agent_title
        ModelPickerTarget.ScheduledTask -> R.string.scheduled_agent_title
        is ModelPickerTarget.ChildTier -> R.string.agent_model_picker_title
    }
    var selectedKey by rememberSaveable { mutableStateOf(selectedModelKey) }
    var saveState by remember { mutableStateOf(AgentSaveState.IDLE) }
    var lastModel by remember { mutableStateOf<ModelSpec?>(null) }
    var lastEffort by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(selectedModelKey) {
        selectedKey = selectedModelKey
    }
    LaunchedEffect(target) {
        if (target is ModelPickerTarget.ChildTier) {
            viewModel.loadNodeProvidersForModelPicker(target.nodeId)
        }
    }
    fun persist(
        model: ModelSpec,
        effort: String = ModelCatalog.normalizeEffort(model, currentEffort),
    ) {
        lastModel = model
        lastEffort = effort
        saveState = AgentSaveState.SAVING
        val onResult: (Result<Unit>) -> Unit = { result ->
            saveState = if (result.isSuccess) AgentSaveState.SAVED else AgentSaveState.ERROR
        }
        when (target) {
            ModelPickerTarget.Director -> viewModel.saveAgentSettings(
                providerId = model.providerId,
                modelId = model.modelId,
                effort = effort,
                thresholdPercent = state.agentSettings.contextThresholdPercent,
                onResult = onResult,
            )
            ModelPickerTarget.ScheduledTask -> viewModel.saveScheduledAgentModel(
                providerId = model.providerId,
                modelId = model.modelId,
                effort = effort,
                onResult = onResult,
            )
            is ModelPickerTarget.ChildTier -> viewModel.saveBuiltinTierModelOverride(
                tierId = target.tierId,
                modelId = model.modelId,
                effort = effort,
                onResult = onResult,
            )
        }
    }
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .testTag("agent_model_picker_screen"),
    ) {
        CollabBackBar(
            title = stringResource(R.string.agent_model_picker_title),
            onBack = { viewModel.back() },
        )
        Column(
            modifier = Modifier
                .weight(1f)
                .align(Alignment.CenterHorizontally)
                .widthIn(max = 640.dp)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(14.dp),
        ) {
            Text(
                text = if (target is ModelPickerTarget.ChildTier) {
                    stringResource(R.string.child_agent_tier_model_picker_hint)
                } else {
                    stringResource(
                        R.string.agent_model_picker_hint,
                        stringResource(targetTitleRes),
                    )
                },
                style = MaterialTheme.typography.bodySmall,
                fontSize = 12.sp,
                lineHeight = 18.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 4.dp),
            )
            AgentAutoSaveRow(
                state = saveState,
                onRetry = {
                    lastModel?.let { model ->
                        persist(model, lastEffort ?: model.defaultEffort)
                    }
                },
            )
            ProviderCatalog.providers.forEach { provider ->
                val prefix = providerPrefix(provider.id)
                val childMode = target is ModelPickerTarget.ChildTier
                val localReady = state.providerKeyPresent[provider.id] == true
                val nodeReady = state.nodeModelProviders[provider.id]
                val models = ModelCatalog.modelsFor(provider.id)
                Column(verticalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(8.dp)) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 2.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(10.dp),
                    ) {
                        ProviderMark(provider = provider, size = 36.dp)
                        Row(
                            modifier = Modifier.weight(1f),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(8.dp),
                        ) {
                            Text(
                                text = provider.name,
                                style = MaterialTheme.typography.titleSmall,
                                fontSize = 14.5.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                            if (childMode) {
                                if (nodeReady != null) {
                                    CollabStatusPill(
                                        text = stringResource(
                                            if (nodeReady) {
                                                R.string.child_agent_provider_node_configured
                                            } else {
                                                R.string.child_agent_provider_node_missing
                                            },
                                        ),
                                        containerColor = if (nodeReady) {
                                            MaterialTheme.colorScheme.primary.copy(alpha = 0.12f)
                                        } else {
                                            MaterialTheme.colorScheme.surfaceVariant
                                        },
                                        contentColor = if (nodeReady) {
                                            MaterialTheme.colorScheme.primary
                                        } else {
                                            MaterialTheme.colorScheme.onSurfaceVariant
                                        },
                                        modifier = Modifier.testTag("picker_node_key_$prefix"),
                                    )
                                }
                            } else {
                                CollabStatusPill(
                                    text = stringResource(
                                        if (localReady) {
                                            R.string.provider_api_key_saved_state
                                        } else {
                                            R.string.provider_api_key_missing_state
                                        },
                                    ),
                                    containerColor = if (localReady) {
                                        MaterialTheme.colorScheme.primary.copy(alpha = 0.12f)
                                    } else {
                                        MaterialTheme.colorScheme.surfaceVariant
                                    },
                                    contentColor = if (localReady) {
                                        MaterialTheme.colorScheme.primary
                                    } else {
                                        MaterialTheme.colorScheme.onSurfaceVariant
                                    },
                                )
                            }
                        }
                        if (!childMode && !localReady) {
                            TextButton(
                                onClick = { viewModel.navigate(AppRoute.ProviderDetail(provider.id)) },
                                modifier = Modifier
                                    .heightIn(min = 44.dp)
                                    .testTag("picker_login_$prefix"),
                                contentPadding = PaddingValues(horizontal = 8.dp),
                            ) {
                                Text(
                                    text = stringResource(R.string.agent_sign_in),
                                    style = MaterialTheme.typography.labelLarge,
                                    color = MaterialTheme.colorScheme.primary,
                                    fontWeight = FontWeight.SemiBold,
                                )
                            }
                        }
                    }
                    Column(verticalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(8.dp)) {
                        models.forEach { model ->
                            ModelOptionCard(
                                model = model,
                                selected = model.key == selectedKey,
                                currentEffortLabel = if (target is ModelPickerTarget.ChildTier) {
                                    val previewEffort = ModelCatalog.normalizeEffort(model, currentEffort)
                                    effortLabel(previewEffort)
                                } else {
                                    null
                                },
                                onClick = {
                                    if (model.key != selectedKey) {
                                        selectedKey = model.key
                                        persist(
                                            model = model,
                                            effort = if (target is ModelPickerTarget.ChildTier) {
                                                ModelCatalog.normalizeEffort(model, currentEffort)
                                            } else {
                                                ModelCatalog.effortForModelPick(model, currentEffort)
                                            },
                                        )
                                    }
                                },
                            )
                        }
                    }
                }
            }
            Spacer(Modifier.height(8.dp))
        }
    }
}

@Composable
internal fun ModelOptionCard(
    model: ModelSpec,
    selected: Boolean,
    onClick: () -> Unit,
    currentEffortLabel: String? = null,
) {
    val provider = ProviderCatalog.require(model.providerId)
    val shape = RoundedCornerShape(18.dp)
    val primary = MaterialTheme.colorScheme.primary
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(if (selected) primary.copy(alpha = 0.06f) else MaterialTheme.colorScheme.surface)
            .border(
                width = 1.dp,
                color = if (selected) primary else LocalCollabColors.current.cardBorder,
                shape = shape,
            )
            .selectable(
                selected = selected,
                role = Role.RadioButton,
                onClick = onClick,
            )
            .testTag("agent_model_${model.modelId}"),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(12.dp),
        ) {
            ProviderMark(provider = provider, size = 40.dp)
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(3.dp),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = model.name,
                        style = MaterialTheme.typography.bodyLarge,
                        fontSize = 14.5.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.weight(1f, fill = false),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (selected) {
                        CollabStatusPill(
                            text = stringResource(R.string.agent_current_model),
                            containerColor = primary.copy(alpha = 0.12f),
                            contentColor = primary,
                        )
                    }
                }
                Text(
                    text = "${provider.name} · " + stringResource(
                        R.string.agent_context_window,
                        contextWindowText(model.contextWindowTokens),
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    fontSize = 11.5.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                val descriptionRes = when (model.modelId) {
                    ProviderCatalog.KIMI_MODEL -> R.string.agent_model_desc_k3_1_pro
                    ProviderCatalog.OPENCODE_GO_MODEL -> R.string.agent_model_desc_deepseek_v4_1_flash
                    else -> null
                }
                if (descriptionRes != null) {
                    Text(
                        text = stringResource(descriptionRes),
                        style = MaterialTheme.typography.bodySmall,
                        fontSize = 11.5.sp,
                        lineHeight = 16.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.9f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Text(
                    text = if (currentEffortLabel != null) {
                        stringResource(R.string.child_agent_summary_effort, currentEffortLabel)
                    } else {
                        stringResource(R.string.effort_default) + " · " + effortLabel(model.defaultEffort)
                    },
                    style = MaterialTheme.typography.bodySmall,
                    fontSize = 11.5.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                )
            }
            Box(
                modifier = Modifier
                    .size(22.dp)
                    .clip(CircleShape)
                    .background(if (selected) primary else Color.Transparent)
                    .border(
                        width = 1.5.dp,
                        color = if (selected) primary else MaterialTheme.colorScheme.outlineVariant,
                        shape = CircleShape,
                    ),
                contentAlignment = Alignment.Center,
            ) {
                if (selected) {
                    Text(
                        text = "✓",
                        color = MaterialTheme.colorScheme.onPrimary,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Bold,
                    )
                }
            }
        }
    }
}

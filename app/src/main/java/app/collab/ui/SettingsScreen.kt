package app.collab.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.collab.AppRoute
import app.collab.CollabUiState
import app.collab.CollabViewModel
import app.collab.R
import app.collab.UiLogic
import app.collab.model.ChildProfile
import app.collab.model.DEFAULT_AGENT_PROMPT
import app.collab.model.ModelInfo
import app.collab.model.ProfileWriteRequest
import app.collab.provider.ModelCatalog
import app.collab.provider.ModelSpec
import app.collab.provider.ProviderCatalog
import app.collab.provider.ProviderSpec
import java.text.NumberFormat
import kotlin.math.roundToInt

@Composable
fun SettingsRootScreen(
    viewModel: CollabViewModel,
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .testTag("settings_screen"),
    ) {
        CollabBackBar(
            title = stringResource(R.string.settings_title),
            onBack = { viewModel.back() },
        )
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
        ) {
            Column(
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .widthIn(max = 640.dp)
                    .fillMaxSize()
                    .navigationBarsPadding()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp, vertical = 12.dp),
            ) {
                QuietCard {
                    Column(modifier = Modifier.padding(6.dp)) {
                        SettingsRow(
                            title = stringResource(R.string.settings_large_models),
                            subtitle = stringResource(R.string.settings_large_models_summary),
                            iconRes = R.drawable.ic_models,
                            onClick = { viewModel.navigate(AppRoute.LargeModels) },
                            testTag = "settings_large_models",
                        )
                        Hairline(Modifier.padding(start = 66.dp, end = 14.dp))
                        SettingsRow(
                            title = stringResource(R.string.settings_agent),
                            subtitle = stringResource(R.string.settings_agent_summary),
                            iconRes = R.drawable.ic_agent,
                            onClick = { viewModel.navigate(AppRoute.Agent) },
                            testTag = "settings_agent",
                        )
                        Hairline(Modifier.padding(start = 66.dp, end = 14.dp))
                        SettingsRow(
                            title = stringResource(R.string.settings_node),
                            subtitle = stringResource(R.string.settings_node_summary),
                            iconRes = R.drawable.ic_node,
                            onClick = { viewModel.navigate(AppRoute.Node) },
                            testTag = "settings_node",
                        )
                    }
                }
                Spacer(Modifier.height(12.dp))
            }
        }
    }
}

@Composable
fun LargeModelsScreen(
    state: CollabUiState,
    viewModel: CollabViewModel,
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .testTag("large_models_screen"),
    ) {
        CollabBackBar(
            title = stringResource(R.string.settings_large_models_title),
            onBack = { viewModel.back() },
        )
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
        ) {
            Column(
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .widthIn(max = 640.dp)
                    .fillMaxSize()
                    .bottomBarAndImePadding()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    text = stringResource(R.string.settings_provider_keys_hint),
                    style = MaterialTheme.typography.bodySmall,
                    fontSize = 12.sp,
                    lineHeight = 18.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 4.dp),
                )
                SectionTitle(stringResource(R.string.settings_providers_section))
                ProviderCatalog.providers.forEach { provider ->
                    ProviderKeyCard(
                        provider = provider,
                        state = state,
                        viewModel = viewModel,
                    )
                }

                SectionTitle(stringResource(R.string.settings_models_catalog_title))
                if (state.models.isEmpty()) {
                    QuietCard {
                        Text(
                            text = stringResource(R.string.settings_models_catalog_empty),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(16.dp),
                        )
                    }
                } else {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        state.models.forEach { model ->
                            ModelCatalogRow(model)
                        }
                    }
                }
                Spacer(Modifier.height(8.dp))
            }
        }
    }
}

@Composable
private fun ProviderKeyCard(
    provider: ProviderSpec,
    state: CollabUiState,
    viewModel: CollabViewModel,
) {
    val prefix = when (provider.id) {
        ProviderCatalog.KIMI_CODE -> "kimi"
        ProviderCatalog.OPENCODE_GO -> "opencode"
        else -> provider.id.replace('-', '_')
    }
    var keyInput by rememberSaveable(provider.id) { mutableStateOf("") }
    var reveal by rememberSaveable(provider.id) { mutableStateOf(false) }
    var loadedApplied by rememberSaveable(provider.id) { mutableStateOf(false) }
    val loadedKey = state.providerKeyLoaded[provider.id]
    LaunchedEffect(state.providerKeysLoadedReady, loadedKey) {
        if (state.providerKeysLoadedReady && !loadedApplied) {
            keyInput = loadedKey.orEmpty()
            loadedApplied = true
        }
    }
    val keyPresent = state.providerKeyPresent[provider.id] == true
    val testing = state.keyTestRunning == provider.id

    QuietCard(modifier = Modifier.testTag("provider_card_$prefix")) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                ProviderMark(provider = provider, size = 44.dp)
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(3.dp),
                ) {
                    Text(
                        text = provider.name,
                        style = MaterialTheme.typography.titleMedium,
                        fontSize = 16.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                }
                CollabStatusPill(
                    text = stringResource(
                        if (keyPresent) {
                            R.string.provider_api_key_saved_state
                        } else {
                            R.string.provider_api_key_missing_state
                        },
                    ),
                    containerColor = if (keyPresent) {
                        MaterialTheme.colorScheme.primary.copy(alpha = 0.12f)
                    } else {
                        MaterialTheme.colorScheme.surfaceVariant
                    },
                    contentColor = if (keyPresent) {
                        MaterialTheme.colorScheme.primary
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                    modifier = Modifier.testTag("${prefix}_key_status"),
                )
            }
            Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(
                    text = stringResource(R.string.provider_endpoint_label),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    text = provider.chatEndpoint,
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 11.5.sp,
                    lineHeight = 16.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            OutlinedTextField(
                value = keyInput,
                onValueChange = { keyInput = it },
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("${prefix}_key_input"),
                label = { Text(stringResource(R.string.provider_api_key_label, provider.name)) },
                placeholder = { Text(stringResource(R.string.provider_api_key_hint)) },
                singleLine = true,
                visualTransformation = if (reveal) {
                    VisualTransformation.None
                } else {
                    PasswordVisualTransformation()
                },
                trailingIcon = {
                    IconButton(
                        onClick = { reveal = !reveal },
                        modifier = Modifier
                            .size(48.dp)
                            .testTag("${prefix}_toggle_reveal"),
                    ) {
                        Icon(
                            painter = painterResource(
                                if (reveal) {
                                    R.drawable.ic_visibility_off
                                } else {
                                    R.drawable.ic_visibility
                                },
                            ),
                            contentDescription = stringResource(
                                if (reveal) R.string.provider_hide_key else R.string.provider_show_key,
                            ),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(20.dp),
                        )
                    }
                },
                shape = CollabFieldShape,
                colors = collabTextFieldColors(),
            )
            Text(
                text = stringResource(R.string.settings_provider_storage_hint),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 4.dp),
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                CollabPrimaryButton(
                    text = stringResource(R.string.action_save),
                    onClick = {
                        val clean = keyInput.trim()
                        keyInput = clean
                        viewModel.saveApiKey(provider.id, clean)
                    },
                    enabled = keyInput.isNotBlank(),
                    modifier = Modifier
                        .weight(1f)
                        .testTag("${prefix}_save_button"),
                )
                CollabSecondaryButton(
                    text = stringResource(R.string.provider_test_action),
                    onClick = { viewModel.testApiKey(provider.id, keyInput) },
                    enabled = state.keyTestRunning == null,
                    modifier = Modifier
                        .weight(1f)
                        .testTag("${prefix}_test_button"),
                )
            }
            if (testing) {
                Row(
                    modifier = Modifier.heightIn(min = 24.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(15.dp),
                        strokeWidth = 2.dp,
                        color = MaterialTheme.colorScheme.primary,
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = stringResource(R.string.provider_test_running),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            } else {
                state.keyTestStatus[provider.id]?.let { status ->
                    BannerMessage(
                        text = status.asString(),
                        isError = status.resId != R.string.provider_test_success,
                    )
                }
            }
            if (keyPresent || keyInput.isNotBlank()) {
                Box(
                    modifier = Modifier.fillMaxWidth(),
                    contentAlignment = Alignment.CenterEnd,
                ) {
                    TextButton(
                        onClick = {
                            keyInput = ""
                            reveal = false
                            viewModel.clearApiKey(provider.id)
                        },
                        modifier = Modifier
                            .heightIn(min = 48.dp)
                            .testTag("${prefix}_clear_button"),
                    ) {
                        Text(
                            text = stringResource(R.string.provider_clear_action),
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.error,
                            fontWeight = FontWeight.Medium,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ModelCatalogRow(model: ModelInfo) {
    val efforts = model.efforts.joinToString(" / ").ifBlank { stringResource(R.string.worker_none) }
    val defaultEffort = model.defaultEffort?.takeIf { it.isNotBlank() }?.let {
        " · " + stringResource(R.string.settings_models_default, effortLabel(it))
    }.orEmpty()
    QuietCard(modifier = Modifier.testTag("model_row_${model.alias}")) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.Top,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(40.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.12f)),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    painter = painterResource(R.drawable.ic_models),
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(20.dp),
                )
            }
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(3.dp),
            ) {
                Text(
                    text = model.name.ifBlank { model.alias },
                    style = MaterialTheme.typography.titleSmall,
                    fontSize = 14.5.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = "${model.alias} · ${model.provider} · ${model.modelId}",
                    style = MaterialTheme.typography.bodySmall,
                    fontSize = 11.5.sp,
                    lineHeight = 16.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = stringResource(R.string.settings_models_efforts, efforts) + defaultEffort,
                    style = MaterialTheme.typography.bodySmall,
                    fontSize = 11.5.sp,
                    lineHeight = 16.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
fun AgentSettingsScreen(
    state: CollabUiState,
    viewModel: CollabViewModel,
) {
    var effort by rememberSaveable { mutableStateOf(state.agentSettings.effort) }
    var thresholdPercent by rememberSaveable {
        mutableIntStateOf(state.agentSettings.contextThresholdPercent)
    }
    var promptExpanded by rememberSaveable { mutableStateOf(false) }
    var showResetConfirm by rememberSaveable { mutableStateOf(false) }
    var selectedModelKey by rememberSaveable { mutableStateOf(state.agentSettings.model.key) }
    val selectedModel: ModelSpec = ModelCatalog.models.firstOrNull { it.key == selectedModelKey }
        ?: state.agentSettings.model

    Column(
        modifier = Modifier
            .fillMaxSize()
            .testTag("settings_agent_screen"),
    ) {
        CollabBackBar(
            title = stringResource(R.string.settings_agent_title),
            onBack = { viewModel.back() },
        )
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
        ) {
            Column(
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .widthIn(max = 640.dp)
                    .fillMaxSize()
                    .bottomBarAndImePadding()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    text = stringResource(R.string.settings_agent_page_hint),
                    style = MaterialTheme.typography.bodySmall,
                    fontSize = 12.sp,
                    lineHeight = 18.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 4.dp),
                )

                SectionTitle(stringResource(R.string.settings_agent_route_section))
                ModelCatalog.models.forEach { model ->
                    ModelOptionCard(
                        model = model,
                        selected = model.key == selectedModel.key,
                        onClick = {
                            selectedModelKey = model.key
                            if (effort !in model.efforts) effort = model.defaultEffort
                        },
                    )
                }

                SectionTitle(stringResource(R.string.settings_agent_preferences_section))
                QuietCard {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(14.dp),
                    ) {
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text(
                                text = stringResource(R.string.agent_effort_label),
                                style = MaterialTheme.typography.titleSmall,
                                fontSize = 14.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                            Text(
                                text = stringResource(R.string.agent_effort_hint),
                                style = MaterialTheme.typography.bodySmall,
                                fontSize = 11.5.sp,
                                lineHeight = 16.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Spacer(Modifier.height(2.dp))
                            SegmentedChoice(
                                options = selectedModel.efforts.map { option ->
                                    option to effortLabel(option)
                                },
                                selected = effort,
                                onSelect = { effort = it },
                                tagPrefix = "agent_effort",
                            )
                        }
                        Hairline()
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            val tokens = state.agentSettings
                                .copy(
                                    providerId = selectedModel.providerId,
                                    modelId = selectedModel.modelId,
                                    contextThresholdPercent = thresholdPercent,
                                )
                                .thresholdTokens
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(
                                    modifier = Modifier.weight(1f),
                                    verticalArrangement = Arrangement.spacedBy(3.dp),
                                ) {
                                    Text(
                                        text = stringResource(R.string.agent_threshold_title),
                                        style = MaterialTheme.typography.titleSmall,
                                        fontSize = 14.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        color = MaterialTheme.colorScheme.onSurface,
                                    )
                                    Text(
                                        text = stringResource(
                                            R.string.agent_threshold_hint,
                                            thresholdPercent,
                                            NumberFormat.getIntegerInstance().format(tokens),
                                        ),
                                        style = MaterialTheme.typography.bodySmall,
                                        fontSize = 11.5.sp,
                                        lineHeight = 16.sp,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                Spacer(Modifier.width(8.dp))
                                CollabStatusPill(
                                    text = "$thresholdPercent%",
                                    containerColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.12f),
                                    contentColor = MaterialTheme.colorScheme.primary,
                                )
                            }
                            CollabSlider(
                                value = thresholdPercent.toFloat(),
                                onValueChange = {
                                    thresholdPercent = it.roundToInt().coerceIn(10, 95)
                                },
                                valueRange = 10f..95f,
                                modifier = Modifier.testTag("agent_threshold_slider"),
                            )
                        }
                    }
                }

                CollabPrimaryButton(
                    text = stringResource(R.string.agent_save_action),
                    onClick = {
                        viewModel.saveAgentSettings(
                            providerId = selectedModel.providerId,
                            modelId = selectedModel.modelId,
                            effort = effort,
                            thresholdPercent = thresholdPercent,
                        )
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("agent_save_button"),
                )

                SectionTitle(stringResource(R.string.settings_agent_context_section))
                QuietCard {
                    Column(
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 48.dp)
                                .testTag("agent_prompt_toggle")
                                .clickable(role = Role.Button) {
                                    promptExpanded = !promptExpanded
                                }
                                .padding(vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(
                                modifier = Modifier.weight(1f),
                                verticalArrangement = Arrangement.spacedBy(2.dp),
                            ) {
                                Text(
                                    text = stringResource(R.string.agent_prompt_label),
                                    style = MaterialTheme.typography.titleSmall,
                                    fontSize = 13.5.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = MaterialTheme.colorScheme.onSurface,
                                )
                                Text(
                                    text = stringResource(R.string.agent_prompt_readonly_note),
                                    style = MaterialTheme.typography.bodySmall,
                                    fontSize = 11.5.sp,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            Spacer(Modifier.width(8.dp))
                            Text(
                                text = stringResource(
                                    if (promptExpanded) {
                                        R.string.agent_prompt_collapse
                                    } else {
                                        R.string.agent_prompt_expand
                                    },
                                ),
                                style = MaterialTheme.typography.labelMedium,
                                fontSize = 12.sp,
                                color = MaterialTheme.colorScheme.primary,
                                fontWeight = FontWeight.SemiBold,
                            )
                            Spacer(Modifier.width(4.dp))
                            Icon(
                                painter = painterResource(
                                    if (promptExpanded) {
                                        R.drawable.ic_chevron_down
                                    } else {
                                        R.drawable.ic_chevron_right
                                    },
                                ),
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(18.dp),
                            )
                        }
                        // The Director prompt is the built-in DEFAULT_AGENT_PROMPT and is never
                        // editable; the toggle only reveals the full read-only text.
                        Text(
                            text = DEFAULT_AGENT_PROMPT,
                            style = MaterialTheme.typography.bodyMedium,
                            fontSize = 13.5.sp,
                            lineHeight = 21.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = if (promptExpanded) Int.MAX_VALUE else 3,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(start = 2.dp, end = 2.dp, bottom = 10.dp)
                                .testTag("agent_prompt_text"),
                        )
                    }
                }

                QuietCard {
                    SettingsRow(
                        title = stringResource(R.string.settings_agent_child_agents),
                        subtitle = stringResource(R.string.settings_child_agents_summary),
                        iconRes = R.drawable.ic_children,
                        onClick = { viewModel.navigate(AppRoute.ChildAgents) },
                        testTag = "settings_child_agents_row",
                    )
                }

                Hairline(Modifier.padding(horizontal = 4.dp))
                CollabSecondaryButton(
                    text = stringResource(R.string.agent_reset_context_action),
                    onClick = { showResetConfirm = true },
                    destructive = true,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("agent_reset_context_button"),
                )
                Spacer(Modifier.height(8.dp))
            }
        }
    }

    if (showResetConfirm) {
        AlertDialog(
            onDismissRequest = { showResetConfirm = false },
            title = { Text(stringResource(R.string.agent_reset_confirm_title)) },
            text = { Text(stringResource(R.string.agent_reset_confirm_message)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        showResetConfirm = false
                        viewModel.resetModelContext()
                    },
                    modifier = Modifier.testTag("agent_reset_confirm"),
                ) {
                    Text(
                        text = stringResource(R.string.agent_reset_confirm_action),
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            },
            dismissButton = {
                TextButton(onClick = { showResetConfirm = false }) {
                    Text(stringResource(R.string.action_cancel))
                }
            },
        )
    }
}

@Composable
private fun ModelOptionCard(
    model: ModelSpec,
    selected: Boolean,
    onClick: () -> Unit,
) {
    val provider = ProviderCatalog.require(model.providerId)
    val shape = RoundedCornerShape(18.dp)
    val primary = MaterialTheme.colorScheme.primary
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(
                if (selected) primary.copy(alpha = 0.06f) else MaterialTheme.colorScheme.surface,
            )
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
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            ProviderMark(provider = provider, size = 40.dp)
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(3.dp),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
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
                    text = model.modelId,
                    style = MaterialTheme.typography.bodySmall,
                    fontSize = 11.5.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    text = "${provider.name} · " + stringResource(
                        R.string.agent_context_window,
                        contextWindowText(model.contextWindowTokens),
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    fontSize = 11.5.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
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

private fun contextWindowText(tokens: Long): String = when {
    tokens >= 1_000_000L && tokens % 1_000_000L == 0L -> "${tokens / 1_000_000L}M"
    tokens >= 1024L && tokens % (1024L * 1024L) == 0L -> "${tokens / (1024L * 1024L)}M"
    tokens >= 1024L && tokens % 1024L == 0L -> "${tokens / 1024L}K"
    else -> tokens.toString()
}

@Composable
fun ChildAgentsScreen(
    state: CollabUiState,
    viewModel: CollabViewModel,
) {
    val profiles = UiLogic.visibleProfiles(state.profiles)
    Column(
        modifier = Modifier
            .fillMaxSize()
            .testTag("settings_child_agents_screen"),
    ) {
        CollabBackBar(
            title = stringResource(R.string.child_agents_title),
            onBack = { viewModel.back() },
            actions = {
                IconButton(
                    onClick = { viewModel.syncNow() },
                    modifier = Modifier
                        .size(48.dp)
                        .testTag("child_agents_refresh"),
                ) {
                    Icon(
                        imageVector = Icons.Default.Refresh,
                        contentDescription = stringResource(R.string.child_agents_refresh_description),
                        tint = MaterialTheme.colorScheme.onBackground,
                    )
                }
                val addEnabled = state.pairedNode != null
                IconButton(
                    onClick = { viewModel.navigate(AppRoute.ChildProfileEdit(null)) },
                    enabled = addEnabled,
                    modifier = Modifier
                        .size(48.dp)
                        .testTag("child_agents_new"),
                ) {
                    Icon(
                        imageVector = Icons.Default.Add,
                        contentDescription = stringResource(R.string.child_agents_new),
                        tint = if (addEnabled) {
                            MaterialTheme.colorScheme.onBackground
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.38f)
                        },
                    )
                }
            },
        )
        if (state.pairedNode == null) {
            BannerMessage(
                text = stringResource(R.string.child_agents_unpaired),
                isError = false,
                modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 6.dp, bottom = 4.dp),
            )
        }
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
        ) {
            if (profiles.isEmpty()) {
                Column(
                    modifier = Modifier
                        .align(Alignment.Center)
                        .widthIn(max = 320.dp)
                        .padding(horizontal = 32.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Box(
                        modifier = Modifier
                            .size(56.dp)
                            .clip(RoundedCornerShape(18.dp))
                            .background(MaterialTheme.colorScheme.primaryContainer),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_children),
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onPrimaryContainer,
                            modifier = Modifier.size(25.dp),
                        )
                    }
                    Spacer(Modifier.height(12.dp))
                    Text(
                        text = stringResource(R.string.child_agents_empty),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                    )
                }
            } else {
                LazyColumn(
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .widthIn(max = 720.dp)
                        .fillMaxSize()
                        .navigationBarsPadding(),
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    items(items = profiles, key = { it.id }) { profile ->
                        ChildProfileRow(
                            profile = profile,
                            state = state,
                            onClick = { viewModel.navigate(AppRoute.ChildProfileEdit(profile.id)) },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ChildProfileRow(
    profile: ChildProfile,
    state: CollabUiState,
    onClick: () -> Unit,
) {
    val modelEffort = UiLogic.modelEffortText(
        modelAlias = profile.modelAlias,
        modelName = state.models.firstOrNull { it.alias == profile.modelAlias }?.name,
        effort = profile.effort,
        models = state.models,
        defaultEffortLabel = stringResource(R.string.effort_default),
    )
    QuietCard(
        modifier = Modifier
            .testTag("profile_row_${profile.id}")
            .clickable(role = Role.Button, onClick = onClick),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 64.dp)
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .size(36.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(MaterialTheme.colorScheme.primaryContainer),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    painter = painterResource(R.drawable.ic_children),
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onPrimaryContainer,
                    modifier = Modifier.size(19.dp),
                )
            }
            Spacer(Modifier.width(12.dp))
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = profile.name,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.weight(1f),
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = stringResource(R.string.child_profile_revision, profile.revision),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Text(
                    text = stringResource(R.string.worker_model_label, modelEffort),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                if (profile.intendedUse.isNotBlank()) {
                    Text(
                        text = profile.intendedUse,
                        style = MaterialTheme.typography.bodySmall,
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
}

@Composable
fun ChildProfileEditScreen(
    profileId: String?,
    state: CollabUiState,
    viewModel: CollabViewModel,
) {
    val profile = profileId?.let { id -> state.profiles.firstOrNull { it.id == id } }
    var initialized by rememberSaveable(profileId) { mutableStateOf(profileId == null) }
    var name by rememberSaveable(profileId) { mutableStateOf("") }
    var intendedUse by rememberSaveable(profileId) { mutableStateOf("") }
    var prompt by rememberSaveable(profileId) { mutableStateOf("") }
    var modelAlias by rememberSaveable(profileId) { mutableStateOf("") }
    var effort by rememberSaveable(profileId) { mutableStateOf("") }
    var revision by rememberSaveable(profileId) { mutableStateOf<Int?>(null) }
    var validationError by rememberSaveable(profileId) { mutableStateOf(false) }
    var showArchiveConfirm by rememberSaveable(profileId) { mutableStateOf(false) }

    LaunchedEffect(profileId, profile?.revision) {
        if (profile == null) return@LaunchedEffect
        if (!initialized) {
            name = profile.name
            intendedUse = profile.intendedUse
            prompt = profile.prompt
            modelAlias = profile.modelAlias
            effort = profile.effort
            revision = profile.revision
            initialized = true
        } else if (revision != profile.revision) {
            // After a revision conflict the store syncs the latest profile; adopt the fresh
            // revision without discarding the user's unsaved fields.
            revision = profile.revision
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .testTag("child_profile_edit_screen"),
    ) {
        CollabBackBar(
            title = stringResource(
                if (profileId == null) {
                    R.string.child_profile_edit_title_new
                } else {
                    R.string.child_profile_edit_title
                },
            ),
            onBack = { viewModel.back() },
        )
        if (profileId != null && profile == null) {
            Box(
                modifier = Modifier.fillMaxSize(),
                contentAlignment = Alignment.Center,
            ) {
                CircularProgressIndicator(
                    modifier = Modifier.size(24.dp),
                    strokeWidth = 2.4.dp,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
        } else {
            val selectedModel = state.models.firstOrNull { it.alias == modelAlias }
            val effortOptions = UiLogic.profileEffortOptions(selectedModel, effort)
            val modelOptions = state.models.map { model ->
                model.alias to "${model.name.ifBlank { model.alias }} (${model.alias}) · ${model.provider}"
            }
            val effortMenuOptions = effortOptions.map { option ->
                option to if (option.isBlank()) {
                    stringResource(R.string.effort_default)
                } else {
                    effortLabel(option)
                }
            }
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .widthIn(max = 640.dp)
                        .fillMaxSize()
                        .bottomBarAndImePadding()
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = 16.dp, vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    val shownRevision = revision ?: profile?.revision
                    if (profileId != null && shownRevision != null) {
                        Text(
                            text = stringResource(R.string.child_profile_revision, shownRevision),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = 4.dp),
                        )
                    }
                    OutlinedTextField(
                        value = name,
                        onValueChange = {
                            name = it
                            validationError = false
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("profile_name_input"),
                        label = { Text(stringResource(R.string.child_profile_name_label)) },
                        singleLine = true,
                        shape = CollabFieldShape,
                        colors = collabTextFieldColors(),
                    )
                    OutlinedTextField(
                        value = intendedUse,
                        onValueChange = { intendedUse = it },
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("profile_intended_use_input"),
                        label = { Text(stringResource(R.string.child_profile_intended_use_label)) },
                        singleLine = true,
                        shape = CollabFieldShape,
                        colors = collabTextFieldColors(),
                    )
                    OutlinedTextField(
                        value = prompt,
                        onValueChange = {
                            prompt = it
                            validationError = false
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 112.dp, max = 190.dp)
                            .testTag("profile_prompt_input"),
                        label = { Text(stringResource(R.string.child_profile_prompt_label)) },
                        minLines = 3,
                        maxLines = 6,
                        shape = CollabFieldShape,
                        colors = collabTextFieldColors(),
                    )
                    if (state.models.isEmpty()) {
                        Text(
                            text = stringResource(R.string.child_profile_model_unavailable),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = 4.dp),
                        )
                    }
                    DropdownField(
                        label = stringResource(R.string.child_profile_model_label),
                        value = modelOptions.firstOrNull { it.first == modelAlias }?.second
                            ?: modelAlias.ifBlank { stringResource(R.string.worker_none) },
                        options = modelOptions,
                        onSelect = { alias ->
                            modelAlias = alias
                            val newModel = state.models.firstOrNull { it.alias == alias }
                            val options = UiLogic.profileEffortOptions(newModel, effort)
                            if (effort !in options) effort = ""
                            validationError = false
                        },
                        enabled = modelOptions.isNotEmpty(),
                        testTag = "profile_model_field",
                    )
                    DropdownField(
                        label = stringResource(R.string.child_profile_effort_label),
                        value = if (effort.isBlank()) {
                            stringResource(R.string.effort_default)
                        } else {
                            effortLabel(effort)
                        },
                        options = effortMenuOptions,
                        onSelect = { effort = it },
                        enabled = effortMenuOptions.isNotEmpty(),
                        testTag = "profile_effort_field",
                    )
                    if (validationError) {
                        BannerMessage(
                            text = stringResource(R.string.child_profile_required),
                            isError = true,
                        )
                    }
                    CollabPrimaryButton(
                        text = stringResource(R.string.child_profile_save_action),
                        onClick = {
                            val cleanName = name.trim()
                            val cleanPrompt = prompt.trim()
                            if (cleanName.isEmpty() || cleanPrompt.isEmpty() || modelAlias.isBlank()) {
                                validationError = true
                            } else {
                                viewModel.saveProfile(
                                    profileId = profileId,
                                    draft = ProfileWriteRequest(
                                        id = profileId,
                                        slug = profile?.slug,
                                        name = cleanName,
                                        intendedUse = intendedUse.trim(),
                                        prompt = cleanPrompt,
                                        modelAlias = modelAlias,
                                        effort = effort.trim(),
                                        revision = revision,
                                    ),
                                ) {
                                    viewModel.navigate(AppRoute.ChildAgents)
                                }
                            }
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("profile_save_button"),
                    )
                    if (profileId != null && profile != null) {
                        CollabSecondaryButton(
                            text = stringResource(R.string.child_profile_archive_action),
                            onClick = { showArchiveConfirm = true },
                            destructive = true,
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("profile_archive_button"),
                        )
                    }
                    Spacer(Modifier.height(8.dp))
                }
            }
        }
    }

    if (showArchiveConfirm && profileId != null && profile != null) {
        AlertDialog(
            onDismissRequest = { showArchiveConfirm = false },
            title = { Text(stringResource(R.string.child_profile_archive_confirm_title)) },
            text = { Text(stringResource(R.string.child_profile_archive_confirm_message)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        showArchiveConfirm = false
                        viewModel.archiveProfile(profileId, revision ?: profile.revision) {
                            viewModel.navigate(AppRoute.ChildAgents)
                        }
                    },
                    modifier = Modifier.testTag("profile_archive_confirm"),
                ) {
                    Text(
                        text = stringResource(R.string.child_profile_archive_confirm_action),
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            },
            dismissButton = {
                TextButton(onClick = { showArchiveConfirm = false }) {
                    Text(stringResource(R.string.action_cancel))
                }
            },
        )
    }
}

@Composable
private fun DropdownField(
    label: String,
    value: String,
    options: List<Pair<String, String>>,
    onSelect: (String) -> Unit,
    enabled: Boolean,
    testTag: String,
    modifier: Modifier = Modifier,
) {
    var expanded by remember { mutableStateOf(false) }
    Box(modifier = modifier.fillMaxWidth()) {
        OutlinedButton(
            onClick = { if (enabled) expanded = true },
            enabled = enabled,
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 58.dp)
                .testTag(testTag),
            shape = CollabFieldShape,
            border = BorderStroke(
                1.dp,
                if (enabled) {
                    LocalCollabColors.current.cardBorder
                } else {
                    LocalCollabColors.current.cardBorder.copy(alpha = 0.55f)
                },
            ),
            colors = ButtonDefaults.outlinedButtonColors(
                containerColor = MaterialTheme.colorScheme.surface,
                contentColor = MaterialTheme.colorScheme.onSurface,
                disabledContainerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f),
                disabledContentColor = MaterialTheme.colorScheme.onSurfaceVariant,
            ),
            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Text(
                        text = label,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        text = value,
                        style = MaterialTheme.typography.bodyMedium,
                        fontSize = 14.5.sp,
                        color = if (enabled) {
                            MaterialTheme.colorScheme.onSurface
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Spacer(Modifier.width(8.dp))
                Icon(
                    painter = painterResource(R.drawable.ic_chevron_down),
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(18.dp),
                )
            }
        }
        DropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false },
            containerColor = MaterialTheme.colorScheme.surface,
            shape = RoundedCornerShape(14.dp),
        ) {
            for ((key, text) in options) {
                DropdownMenuItem(
                    text = {
                        Text(
                            text = text,
                            style = MaterialTheme.typography.bodyMedium,
                            fontSize = 14.5.sp,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                    },
                    onClick = {
                        expanded = false
                        onSelect(key)
                    },
                    modifier = Modifier.testTag("$testTag:option:$key"),
                )
            }
        }
    }
}

@Composable
fun NodeSettingsScreen(
    state: CollabUiState,
    viewModel: CollabViewModel,
) {
    var showRevokeConfirm by rememberSaveable { mutableStateOf(false) }
    val paired = state.pairedNode
    val syncStatus = state.syncStatus
    Column(
        modifier = Modifier
            .fillMaxSize()
            .testTag("settings_node_screen"),
    ) {
        CollabBackBar(
            title = stringResource(R.string.node_title),
            onBack = { viewModel.back() },
        )
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
        ) {
            Column(
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .widthIn(max = 640.dp)
                    .fillMaxSize()
                    .navigationBarsPadding()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                QuietCard {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            StatusDot(
                                color = if (paired == null) {
                                    MaterialTheme.colorScheme.onSurfaceVariant
                                } else {
                                    MaterialTheme.colorScheme.primary
                                },
                                size = 8.dp,
                            )
                            Spacer(Modifier.width(8.dp))
                            Text(
                                text = stringResource(R.string.node_status_label),
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.weight(1f),
                            )
                            Text(
                                text = stringResource(
                                    if (paired == null) {
                                        R.string.node_not_paired
                                    } else {
                                        R.string.node_paired
                                    },
                                ),
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold,
                                color = if (paired == null) {
                                    MaterialTheme.colorScheme.onSurfaceVariant
                                } else {
                                    MaterialTheme.colorScheme.primary
                                },
                            )
                        }
                        if (paired == null && state.pairingResetRequired) {
                            BannerMessage(
                                text = stringResource(R.string.node_pairing_reset_notice),
                                isError = true,
                                modifier = Modifier.testTag("node_pairing_reset_notice"),
                            )
                        }
                        if (paired == null) {
                            Text(
                                text = stringResource(R.string.node_unpaired_hint),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(top = 2.dp),
                            )
                        } else {
                            Hairline(Modifier.padding(vertical = 4.dp))
                            NodeInfoLine(
                                text = stringResource(R.string.node_name_label, paired.nodeName),
                                color = MaterialTheme.colorScheme.onSurface,
                                maxLines = 3,
                            )
                            NodeInfoLine(
                                text = stringResource(R.string.node_origin_label, paired.origin),
                                maxLines = 3,
                            )
                            NodeInfoLine(
                                text = stringResource(R.string.node_device_label, paired.deviceId),
                                maxLines = 2,
                            )
                            NodeInfoLine(
                                text = stringResource(
                                    R.string.node_cursor_label,
                                    state.syncCursor.epoch ?: "—",
                                    state.syncCursor.lastSeq,
                                ),
                                maxLines = 2,
                            )
                            Hairline(Modifier.padding(vertical = 4.dp))
                            val syncStateText = when {
                                syncStatus.usingWebSocket -> stringResource(
                                    R.string.node_sync_state_websocket,
                                )
                                syncStatus.connected -> stringResource(
                                    R.string.node_sync_state_polling,
                                )
                                else -> stringResource(R.string.node_sync_state_offline)
                            }
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                StatusDot(
                                    color = if (syncStatus.connected) {
                                        MaterialTheme.colorScheme.primary
                                    } else {
                                        MaterialTheme.colorScheme.onSurfaceVariant
                                    },
                                    size = 6.dp,
                                )
                                Spacer(Modifier.width(8.dp))
                                Text(
                                    text = syncStateText,
                                    style = MaterialTheme.typography.labelMedium,
                                    color = if (syncStatus.connected) {
                                        MaterialTheme.colorScheme.primary
                                    } else {
                                        MaterialTheme.colorScheme.onSurfaceVariant
                                    },
                                    fontWeight = FontWeight.Medium,
                                )
                            }
                            syncStatus.lastError?.takeIf { it.isNotBlank() }?.let { error ->
                                BannerMessage(
                                    text = stringResource(R.string.node_sync_error, error.take(200)),
                                    isError = true,
                                )
                            }
                        }
                    }
                }

                if (paired != null) {
                    QuietCard {
                        Column {
                            SettingsRow(
                                title = stringResource(R.string.node_projects_title),
                                subtitle = stringResource(R.string.node_projects_summary),
                                iconRes = R.drawable.ic_document,
                                onClick = { viewModel.navigate(AppRoute.NodeProjects) },
                                testTag = "node_projects_row",
                            )
                            Hairline(Modifier.padding(start = 64.dp, end = 14.dp))
                            SettingsRow(
                                title = stringResource(R.string.node_models_title),
                                subtitle = stringResource(R.string.node_models_summary),
                                iconRes = R.drawable.ic_models,
                                onClick = { viewModel.navigate(AppRoute.NodeModels) },
                                testTag = "node_models_row",
                            )
                            Hairline(Modifier.padding(start = 64.dp, end = 14.dp))
                            SettingsRow(
                                title = stringResource(R.string.node_profiles_title),
                                subtitle = stringResource(R.string.node_profiles_summary),
                                iconRes = R.drawable.ic_children,
                                onClick = { viewModel.navigate(AppRoute.ChildAgents) },
                                testTag = "node_profiles_row",
                            )
                            Hairline(Modifier.padding(start = 64.dp, end = 14.dp))
                            SettingsRow(
                                title = stringResource(R.string.node_providers_title),
                                subtitle = stringResource(R.string.node_providers_summary),
                                iconRes = R.drawable.ic_agent,
                                onClick = { viewModel.navigate(AppRoute.NodeProviders) },
                                testTag = "node_providers_row",
                            )
                            Hairline(Modifier.padding(start = 64.dp, end = 14.dp))
                            SettingsRow(
                                title = stringResource(R.string.node_config_title),
                                subtitle = stringResource(R.string.node_config_summary),
                                iconRes = R.drawable.ic_node,
                                onClick = { viewModel.navigate(AppRoute.NodeConfig) },
                                testTag = "node_config_row",
                            )
                            Hairline(Modifier.padding(start = 64.dp, end = 14.dp))
                            SettingsRow(
                                title = stringResource(R.string.node_devices_title),
                                subtitle = stringResource(R.string.node_devices_summary),
                                iconRes = R.drawable.ic_visibility,
                                onClick = { viewModel.navigate(AppRoute.NodeDevices) },
                                testTag = "node_devices_row",
                            )
                            Hairline(Modifier.padding(start = 64.dp, end = 14.dp))
                            SettingsRow(
                                title = stringResource(R.string.node_logs_title),
                                subtitle = stringResource(R.string.node_logs_summary),
                                iconRes = R.drawable.ic_document,
                                onClick = { viewModel.navigate(AppRoute.NodeLogs) },
                                testTag = "node_logs_row",
                            )
                        }
                    }
                }

                if (paired == null) {
                    CollabPrimaryButton(
                        text = stringResource(R.string.node_pair_action),
                        onClick = { viewModel.navigate(AppRoute.PairScanner) },
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("node_pair_button"),
                    )
                } else {
                    CollabPrimaryButton(
                        text = stringResource(R.string.node_sync_now_action),
                        onClick = { viewModel.syncNow() },
                        enabled = !syncStatus.syncing,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("node_sync_button"),
                    )
                    CollabSecondaryButton(
                        text = stringResource(R.string.node_pair_action),
                        onClick = { viewModel.navigate(AppRoute.PairScanner) },
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("node_pair_button"),
                    )
                    Hairline(Modifier.padding(vertical = 4.dp))
                    CollabSecondaryButton(
                        text = stringResource(R.string.node_revoke_action),
                        onClick = { showRevokeConfirm = true },
                        destructive = true,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("node_revoke_button"),
                    )
                }
                Spacer(Modifier.height(8.dp))
            }
        }
    }

    if (showRevokeConfirm) {
        AlertDialog(
            onDismissRequest = { showRevokeConfirm = false },
            title = { Text(stringResource(R.string.node_revoke_confirm_title)) },
            text = { Text(stringResource(R.string.node_revoke_confirm_message)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        showRevokeConfirm = false
                        viewModel.revokePairing()
                    },
                    modifier = Modifier.testTag("node_revoke_confirm"),
                ) {
                    Text(
                        text = stringResource(R.string.node_revoke_confirm_action),
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            },
            dismissButton = {
                TextButton(onClick = { showRevokeConfirm = false }) {
                    Text(stringResource(R.string.action_cancel))
                }
            },
        )
    }
}

@Composable
private fun NodeInfoLine(
    text: String,
    color: androidx.compose.ui.graphics.Color = MaterialTheme.colorScheme.onSurfaceVariant,
    maxLines: Int = 2,
) {
    Text(
        text = text,
        style = MaterialTheme.typography.bodySmall,
        fontSize = 12.5.sp,
        lineHeight = 19.sp,
        color = color,
        maxLines = maxLines,
        overflow = TextOverflow.Ellipsis,
    )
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

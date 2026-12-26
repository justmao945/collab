package app.collab.ui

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
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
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
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.collab.AppRoute
import app.collab.CollabUiState
import app.collab.CollabViewModel
import app.collab.R
import app.collab.UiLogic
import app.collab.model.ChildProfile
import app.collab.model.DEFAULT_AGENT_PROMPT
import app.collab.model.KIMI_CHAT_ENDPOINT
import app.collab.model.KIMI_MODEL
import app.collab.model.ModelInfo
import app.collab.model.ProfileWriteRequest
import app.collab.model.THINKING_EFFORTS
import app.collab.model.TOOL_POLICIES
import app.collab.model.TOOL_POLICY_READ_ONLY
import app.collab.model.TOOL_POLICY_READ_WRITE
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
        Column(
            modifier = Modifier
                .fillMaxSize()
                .navigationBarsPadding()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            SettingsNavRow(
                title = stringResource(R.string.settings_large_models),
                onClick = { viewModel.navigate(AppRoute.LargeModels) },
                testTag = "settings_large_models",
            )
            SettingsNavRow(
                title = stringResource(R.string.settings_agent),
                onClick = { viewModel.navigate(AppRoute.Agent) },
                testTag = "settings_agent",
            )
            SettingsNavRow(
                title = stringResource(R.string.settings_server),
                onClick = { viewModel.navigate(AppRoute.Server) },
                testTag = "settings_server",
            )
        }
    }
}

@Composable
private fun SettingsNavRow(
    title: String,
    onClick: () -> Unit,
    testTag: String,
) {
    QuietCard(
        modifier = Modifier
            .testTag(testTag)
            .clickable(onClick = onClick),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.weight(1f),
            )
            Text(
                text = "›",
                style = MaterialTheme.typography.titleLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
fun LargeModelsScreen(
    state: CollabUiState,
    viewModel: CollabViewModel,
) {
    var keyInput by rememberSaveable { mutableStateOf("") }
    var reveal by rememberSaveable { mutableStateOf(false) }
    var loadedApplied by rememberSaveable { mutableStateOf(false) }

    LaunchedEffect(state.kimiKeyLoadedReady) {
        if (state.kimiKeyLoadedReady && !loadedApplied) {
            keyInput = state.kimiKeyLoaded.orEmpty()
            loadedApplied = true
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .testTag("large_models_screen"),
    ) {
        CollabBackBar(
            title = stringResource(R.string.settings_large_models_title),
            onBack = { viewModel.back() },
        )
        Column(
            modifier = Modifier
                .fillMaxSize()
                .bottomBarAndImePadding()
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            SectionTitle(stringResource(R.string.kimi_section_title))
            QuietCard {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = stringResource(R.string.kimi_endpoint_label),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        text = KIMI_CHAT_ENDPOINT,
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Text(
                        text = stringResource(
                            if (state.kimiKeyPresent) {
                                R.string.kimi_api_key_saved_state
                            } else {
                                R.string.kimi_api_key_missing_state
                            },
                        ),
                        style = MaterialTheme.typography.labelMedium,
                        color = if (state.kimiKeyPresent) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                    )
                    OutlinedTextField(
                        value = keyInput,
                        onValueChange = { keyInput = it },
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("kimi_key_input"),
                        label = { Text(stringResource(R.string.kimi_api_key_label)) },
                        placeholder = { Text(stringResource(R.string.kimi_api_key_hint)) },
                        singleLine = true,
                        visualTransformation = if (reveal) {
                            VisualTransformation.None
                        } else {
                            PasswordVisualTransformation()
                        },
                        shape = RoundedCornerShape(16.dp),
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        TextButton(
                            onClick = { reveal = !reveal },
                            modifier = Modifier.testTag("kimi_toggle_reveal"),
                        ) {
                            Text(
                                stringResource(
                                    if (reveal) R.string.kimi_hide_key else R.string.kimi_show_key,
                                ),
                            )
                        }
                        Spacer(Modifier.weight(1f))
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Button(
                            onClick = {
                                val clean = keyInput.trim()
                                keyInput = clean
                                viewModel.saveApiKey(clean)
                            },
                            modifier = Modifier.testTag("kimi_save_button"),
                        ) {
                            Text(stringResource(R.string.kimi_save_action))
                        }
                        OutlinedButton(
                            onClick = { viewModel.testApiKey(keyInput) },
                            enabled = !state.kimiTestRunning,
                            modifier = Modifier.testTag("kimi_test_button"),
                        ) {
                            Text(stringResource(R.string.kimi_test_action))
                        }
                        TextButton(
                            onClick = {
                                keyInput = ""
                                reveal = false
                                viewModel.clearApiKey()
                            },
                            modifier = Modifier.testTag("kimi_clear_button"),
                        ) {
                            Text(
                                text = stringResource(R.string.kimi_clear_action),
                                color = MaterialTheme.colorScheme.error,
                            )
                        }
                    }
                    if (state.kimiTestRunning) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(16.dp),
                                strokeWidth = 2.dp,
                            )
                            Spacer(Modifier.width(8.dp))
                            Text(
                                text = stringResource(R.string.kimi_test_running),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    } else {
                        state.kimiTestStatus?.let { status ->
                            BannerMessage(
                                text = status.asString(),
                                isError = status.resId == R.string.kimi_test_failed,
                            )
                        }
                    }
                }
            }

            SectionTitle(stringResource(R.string.settings_models_catalog_title))
            if (state.models.isEmpty()) {
                Text(
                    text = stringResource(R.string.settings_models_catalog_empty),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                for (model in state.models) {
                    ModelCatalogRow(model)
                }
            }
            Spacer(Modifier.height(8.dp))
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
        Column(
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            Text(
                text = model.name.ifBlank { model.alias },
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Text(
                text = "${model.alias} · ${model.provider} · ${model.modelId}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = stringResource(R.string.settings_models_efforts, efforts) + defaultEffort,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
fun AgentSettingsScreen(
    state: CollabUiState,
    viewModel: CollabViewModel,
) {
    var prompt by rememberSaveable { mutableStateOf(state.agentSettings.prompt) }
    var effort by rememberSaveable { mutableStateOf(state.agentSettings.effort) }
    var thresholdPercent by rememberSaveable {
        mutableIntStateOf(state.agentSettings.contextThresholdPercent)
    }
    var showResetConfirm by rememberSaveable { mutableStateOf(false) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .testTag("settings_agent_screen"),
    ) {
        CollabBackBar(
            title = stringResource(R.string.settings_agent_title),
            onBack = { viewModel.back() },
        )
        Column(
            modifier = Modifier
                .fillMaxSize()
                .bottomBarAndImePadding()
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            OutlinedTextField(
                value = prompt,
                onValueChange = { prompt = it },
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("agent_prompt_input"),
                label = { Text(stringResource(R.string.agent_prompt_label)) },
                minLines = 5,
                maxLines = 12,
                shape = RoundedCornerShape(16.dp),
            )
            QuietCard {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = stringResource(R.string.agent_model_label),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        text = stringResource(R.string.agent_model_fixed),
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                }
            }
            Text(
                text = stringResource(R.string.agent_effort_label),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for (option in THINKING_EFFORTS) {
                    FilterChip(
                        selected = effort == option,
                        onClick = { effort = option },
                        label = { Text(effortLabel(option)) },
                        modifier = Modifier.testTag("agent_effort_$option"),
                    )
                }
            }
            val tokens = state.agentSettings.copy(contextThresholdPercent = thresholdPercent).thresholdTokens
            Text(
                text = stringResource(
                    R.string.agent_threshold_label,
                    thresholdPercent,
                    NumberFormat.getIntegerInstance().format(tokens),
                ),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Slider(
                value = thresholdPercent.toFloat(),
                onValueChange = {
                    thresholdPercent = it.roundToInt().coerceIn(10, 95)
                },
                valueRange = 10f..95f,
                steps = 84,
                modifier = Modifier.testTag("agent_threshold_slider"),
            )
            Button(
                onClick = {
                    val cleanPrompt = prompt.trim().ifBlank { DEFAULT_AGENT_PROMPT }
                    prompt = cleanPrompt
                    viewModel.saveAgentSettings(cleanPrompt, effort, thresholdPercent)
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("agent_save_button"),
            ) {
                Text(stringResource(R.string.agent_save_action))
            }
            QuietCard(
                modifier = Modifier
                    .testTag("settings_child_agents_row")
                    .clickable { viewModel.navigate(AppRoute.ChildAgents) },
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = stringResource(R.string.settings_agent_child_agents),
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.weight(1f),
                    )
                    Text(
                        text = "›",
                        style = MaterialTheme.typography.titleLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            OutlinedButton(
                onClick = { showResetConfirm = true },
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("agent_reset_context_button"),
            ) {
                Text(
                    text = stringResource(R.string.agent_reset_context_action),
                    color = MaterialTheme.colorScheme.error,
                )
            }
            Spacer(Modifier.height(8.dp))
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
                    modifier = Modifier.testTag("child_agents_refresh"),
                ) {
                    Icon(
                        imageVector = Icons.Default.Refresh,
                        contentDescription = stringResource(R.string.child_agents_refresh_description),
                        tint = MaterialTheme.colorScheme.onBackground,
                    )
                }
                IconButton(
                    onClick = { viewModel.navigate(AppRoute.ChildProfileEdit(null)) },
                    enabled = state.pairedServer != null,
                    modifier = Modifier.testTag("child_agents_new"),
                ) {
                    Icon(
                        imageVector = Icons.Default.Add,
                        contentDescription = stringResource(R.string.child_agents_new),
                        tint = MaterialTheme.colorScheme.onBackground,
                    )
                }
            },
        )
        if (state.pairedServer == null) {
            Text(
                text = stringResource(R.string.child_agents_unpaired),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 18.dp, vertical = 8.dp),
            )
        }
        if (profiles.isEmpty()) {
            Box(
                modifier = Modifier.fillMaxSize(),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = stringResource(R.string.child_agents_empty),
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        } else {
            LazyColumn(
                modifier = Modifier
                    .fillMaxSize()
                    .navigationBarsPadding(),
                contentPadding = PaddingValues(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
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
            .clickable(onClick = onClick),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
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
            Text(
                text = toolPolicyLabel(profile.toolPolicy),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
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
    var toolPolicy by rememberSaveable(profileId) { mutableStateOf(TOOL_POLICY_READ_ONLY) }
    var defaultProjectId by rememberSaveable(profileId) { mutableStateOf("") }
    var revision by rememberSaveable(profileId) { mutableStateOf<Int?>(null) }
    var validationError by rememberSaveable(profileId) { mutableStateOf(false) }
    var showArchiveConfirm by rememberSaveable(profileId) { mutableStateOf(false) }

    LaunchedEffect(profileId, profile?.revision) {
        if (!initialized && profile != null) {
            name = profile.name
            intendedUse = profile.intendedUse
            prompt = profile.prompt
            modelAlias = profile.modelAlias
            effort = profile.effort
            toolPolicy = profile.toolPolicy.takeIf { it in TOOL_POLICIES } ?: TOOL_POLICY_READ_ONLY
            defaultProjectId = profile.defaultProjectId.orEmpty()
            revision = profile.revision
            initialized = true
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
                CircularProgressIndicator()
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
            val projectOptions = listOf("" to stringResource(R.string.child_profile_none)) +
                state.projects.map { it.id to it.name }
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .bottomBarAndImePadding()
                    .verticalScroll(rememberScrollState())
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                if (profileId != null && profile != null) {
                    Text(
                        text = stringResource(R.string.child_profile_revision, profile.revision),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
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
                    shape = RoundedCornerShape(16.dp),
                )
                OutlinedTextField(
                    value = intendedUse,
                    onValueChange = { intendedUse = it },
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("profile_intended_use_input"),
                    label = { Text(stringResource(R.string.child_profile_intended_use_label)) },
                    singleLine = true,
                    shape = RoundedCornerShape(16.dp),
                )
                OutlinedTextField(
                    value = prompt,
                    onValueChange = {
                        prompt = it
                        validationError = false
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("profile_prompt_input"),
                    label = { Text(stringResource(R.string.child_profile_prompt_label)) },
                    minLines = 4,
                    maxLines = 10,
                    shape = RoundedCornerShape(16.dp),
                )
                if (state.models.isEmpty()) {
                    Text(
                        text = stringResource(R.string.child_profile_model_unavailable),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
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
                Text(
                    text = stringResource(R.string.child_profile_tool_policy_label),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    for (policy in TOOL_POLICIES) {
                        FilterChip(
                            selected = toolPolicy == policy,
                            onClick = { toolPolicy = policy },
                            label = { Text(toolPolicyLabel(policy)) },
                            modifier = Modifier.testTag("profile_tool_$policy"),
                        )
                    }
                }
                DropdownField(
                    label = stringResource(R.string.child_profile_default_project_label),
                    value = projectOptions.firstOrNull { it.first == defaultProjectId }?.second
                        ?: stringResource(R.string.child_profile_none),
                    options = projectOptions,
                    onSelect = { defaultProjectId = it },
                    enabled = state.projects.isNotEmpty(),
                    testTag = "profile_default_project_field",
                )
                if (validationError) {
                    BannerMessage(
                        text = stringResource(R.string.child_profile_required),
                        isError = true,
                    )
                }
                Button(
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
                                    toolPolicy = toolPolicy,
                                    defaultProjectId = defaultProjectId.takeIf { it.isNotBlank() },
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
                ) {
                    Text(stringResource(R.string.child_profile_save_action))
                }
                if (profileId != null && profile != null) {
                    OutlinedButton(
                        onClick = { showArchiveConfirm = true },
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("profile_archive_button"),
                    ) {
                        Text(
                            text = stringResource(R.string.child_profile_archive_action),
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                }
                Spacer(Modifier.height(8.dp))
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
                .testTag(testTag),
            shape = RoundedCornerShape(16.dp),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp),
        ) {
            Column(
                modifier = Modifier.fillMaxWidth(),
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
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        DropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false },
        ) {
            for ((key, text) in options) {
                DropdownMenuItem(
                    text = { Text(text) },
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
fun ServerSettingsScreen(
    state: CollabUiState,
    viewModel: CollabViewModel,
) {
    var showRevokeConfirm by rememberSaveable { mutableStateOf(false) }
    val paired = state.pairedServer
    val syncStatus = state.syncStatus
    Column(
        modifier = Modifier
            .fillMaxSize()
            .testTag("settings_server_screen"),
    ) {
        CollabBackBar(
            title = stringResource(R.string.server_title),
            onBack = { viewModel.back() },
        )
        Column(
            modifier = Modifier
                .fillMaxSize()
                .navigationBarsPadding()
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            QuietCard {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = stringResource(R.string.server_status_label),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        text = stringResource(
                            if (paired == null) R.string.server_not_paired else R.string.server_paired,
                        ),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = if (paired == null) {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        } else {
                            MaterialTheme.colorScheme.primary
                        },
                    )
                    if (paired != null) {
                        Text(
                            text = stringResource(R.string.server_name_label, paired.serverName),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        Text(
                            text = stringResource(R.string.server_origin_label, paired.origin),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Text(
                            text = stringResource(R.string.server_device_label, paired.deviceId),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Text(
                            text = stringResource(
                                R.string.server_cursor_label,
                                state.syncCursor.epoch ?: "—",
                                state.syncCursor.lastSeq,
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        val syncStateText = when {
                            syncStatus.usingWebSocket -> stringResource(R.string.server_sync_state_websocket)
                            syncStatus.connected -> stringResource(R.string.server_sync_state_polling)
                            else -> stringResource(R.string.server_sync_state_offline)
                        }
                        Text(
                            text = syncStateText,
                            style = MaterialTheme.typography.labelMedium,
                            color = if (syncStatus.connected) {
                                MaterialTheme.colorScheme.primary
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            },
                        )
                        syncStatus.lastError?.takeIf { it.isNotBlank() }?.let { error ->
                            BannerMessage(
                                text = stringResource(R.string.server_sync_error, error.take(200)),
                                isError = true,
                            )
                        }
                    }
                }
            }
            Button(
                onClick = { viewModel.navigate(AppRoute.PairScanner) },
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("server_pair_button"),
            ) {
                Text(stringResource(R.string.server_pair_action))
            }
            if (paired != null) {
                OutlinedButton(
                    onClick = { viewModel.syncNow() },
                    enabled = !syncStatus.syncing,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("server_sync_button"),
                ) {
                    Text(stringResource(R.string.server_sync_now_action))
                }
                OutlinedButton(
                    onClick = { showRevokeConfirm = true },
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("server_revoke_button"),
                ) {
                    Text(
                        text = stringResource(R.string.server_revoke_action),
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }
            Spacer(Modifier.height(8.dp))
        }
    }

    if (showRevokeConfirm) {
        AlertDialog(
            onDismissRequest = { showRevokeConfirm = false },
            title = { Text(stringResource(R.string.server_revoke_confirm_title)) },
            text = { Text(stringResource(R.string.server_revoke_confirm_message)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        showRevokeConfirm = false
                        viewModel.revokePairing()
                    },
                    modifier = Modifier.testTag("server_revoke_confirm"),
                ) {
                    Text(
                        text = stringResource(R.string.server_revoke_confirm_action),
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
fun effortLabel(effort: String): String {
    val res = when (effort) {
        "low" -> R.string.effort_low
        "high" -> R.string.effort_high
        "max" -> R.string.effort_max
        else -> null
    }
    return if (res != null) stringResource(res) else effort
}

@Composable
fun toolPolicyLabel(policy: String): String = when (policy) {
    TOOL_POLICY_READ_WRITE -> stringResource(R.string.tool_policy_read_write)
    TOOL_POLICY_READ_ONLY -> stringResource(R.string.tool_policy_read_only)
    else -> policy
}

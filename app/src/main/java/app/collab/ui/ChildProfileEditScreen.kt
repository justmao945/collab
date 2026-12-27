package app.collab.ui

import androidx.compose.foundation.BorderStroke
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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.collab.AppRoute
import app.collab.CollabUiState
import app.collab.CollabViewModel
import app.collab.R
import app.collab.UiLogic
import app.collab.model.ProfileWriteRequest

@Composable
fun ChildProfileEditScreen(
    profileId: String?,
    state: CollabUiState,
    viewModel: CollabViewModel,
) {
    val profile = profileId?.let { id -> state.profiles.firstOrNull { it.id == id } }
    val paired = state.pairedNode
    val syncUnavailable = childAgentsSyncUnavailable(state)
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
        when {
            paired == null -> {
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth(),
                ) {
                    SettingsNotice(
                        title = stringResource(R.string.node_not_paired),
                        message = stringResource(R.string.child_agents_unpaired),
                        modifier = Modifier.align(Alignment.Center),
                    )
                }
            }

            profileId != null && profile == null -> {
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth(),
                    contentAlignment = Alignment.Center,
                ) {
                    if (syncUnavailable) {
                        SettingsNotice(
                            title = stringResource(R.string.child_agents_sync_unavailable_title),
                            message = stringResource(R.string.child_agents_sync_unavailable),
                        )
                    } else {
                        CircularProgressIndicator(
                            modifier = Modifier.size(24.dp),
                            strokeWidth = 2.4.dp,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }
                }
            }

            else -> {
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
                    SettingsScrollContent(
                        modifier = Modifier.align(Alignment.TopCenter),
                        spacing = 12.dp,
                    ) {
                        val nodeName = paired.nodeName.ifBlank { paired.origin }
                        SettingsPageHint(
                            stringResource(R.string.child_profile_sync_source, nodeName),
                        )
                        if (syncUnavailable) {
                            BannerMessage(
                                text = stringResource(R.string.child_agents_sync_unavailable),
                                isError = false,
                            )
                        }
                        val shownRevision = revision ?: profile?.revision
                        if (profileId != null && shownRevision != null) {
                            SettingsPageHint(
                                stringResource(R.string.child_profile_revision, shownRevision),
                            )
                        }

                        SectionTitle(stringResource(R.string.child_profile_details_section))
                        QuietCard {
                            Column(
                                modifier = Modifier.padding(18.dp),
                                verticalArrangement = Arrangement.spacedBy(14.dp),
                            ) {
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
                                    label = {
                                        Text(stringResource(R.string.child_profile_intended_use_label))
                                    },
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
                            }
                        }

                        SectionTitle(stringResource(R.string.child_profile_model_section))
                        QuietCard {
                            Column(
                                modifier = Modifier.padding(18.dp),
                                verticalArrangement = Arrangement.spacedBy(14.dp),
                            ) {
                                if (state.models.isEmpty()) {
                                    Text(
                                        text = stringResource(R.string.child_profile_model_unavailable),
                                        style = MaterialTheme.typography.bodySmall,
                                        fontSize = 11.5.sp,
                                        lineHeight = 16.sp,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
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
                            }
                        }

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
                            Hairline(Modifier.padding(horizontal = 4.dp))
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
                .heightIn(min = 56.dp)
                .testTag(testTag),
            shape = CollabFieldShape,
            border = BorderStroke(
                1.dp,
                if (enabled) {
                    MaterialTheme.colorScheme.outlineVariant
                } else {
                    MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f)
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
                        fontSize = 11.sp,
                        lineHeight = 15.sp,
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

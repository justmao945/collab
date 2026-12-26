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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.collab.AppRoute
import app.collab.CollabUiState
import app.collab.CollabViewModel
import app.collab.R
import app.collab.model.ModelWriteRequest
import app.collab.model.NodeLimits
import app.collab.model.NodeModel
import app.collab.model.NodeProvider
import app.collab.model.ProjectDetail
import app.collab.model.ProjectWriteRequest

@Composable
fun NodeProjectsScreen(
    state: CollabUiState,
    viewModel: CollabViewModel,
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .testTag("node_projects_screen"),
    ) {
        CollabBackBar(
            title = stringResource(R.string.node_projects_title),
            onBack = { viewModel.back() },
            actions = {
                IconButton(
                    onClick = { viewModel.loadNodeProjects() },
                    modifier = Modifier
                        .size(48.dp)
                        .testTag("node_projects_refresh"),
                ) {
                    Icon(
                        imageVector = Icons.Default.Refresh,
                        contentDescription = stringResource(R.string.node_refresh_description),
                        tint = MaterialTheme.colorScheme.onBackground,
                    )
                }
                IconButton(
                    onClick = { viewModel.navigate(AppRoute.NodeProjectEdit(null)) },
                    modifier = Modifier
                        .size(48.dp)
                        .testTag("node_project_add"),
                ) {
                    Icon(
                        imageVector = Icons.Default.Add,
                        contentDescription = stringResource(R.string.node_project_new),
                        tint = MaterialTheme.colorScheme.onBackground,
                    )
                }
            },
        )
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
        ) {
            when {
                state.nodeProjectsLoading && state.nodeProjects.isEmpty() -> {
                    CircularProgressIndicator(
                        modifier = Modifier
                            .align(Alignment.Center)
                            .size(26.dp),
                        strokeWidth = 2.4.dp,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }

                state.nodeProjects.isEmpty() -> {
                    EmptyNodeMessage(
                        text = stringResource(R.string.node_projects_empty),
                        modifier = Modifier.align(Alignment.Center),
                    )
                }

                else -> {
                    LazyColumn(
                        modifier = Modifier
                            .align(Alignment.TopCenter)
                            .widthIn(max = 720.dp)
                            .fillMaxSize()
                            .navigationBarsPadding(),
                        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        items(items = state.nodeProjects, key = { it.id }) { project ->
                            NodeProjectRow(
                                project = project,
                                onClick = {
                                    viewModel.navigate(AppRoute.NodeProjectEdit(project.id))
                                },
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun NodeProjectRow(
    project: ProjectDetail,
    onClick: () -> Unit,
) {
    QuietCard(
        modifier = Modifier
            .testTag("node_project_row_${project.id}")
            .clickable(role = Role.Button, onClick = onClick),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 13.dp),
            verticalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = project.name.ifBlank { project.id },
                    style = MaterialTheme.typography.titleSmall,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.weight(1f),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    text = stringResource(R.string.node_project_revision, project.revision),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Text(
                text = project.id,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (project.root.isNotBlank()) {
                Text(
                    text = project.root,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Text(
                text = stringResource(
                    R.string.node_project_active_workers,
                    project.activeWorkers,
                ),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
fun NodeProjectEditScreen(
    projectId: String?,
    state: CollabUiState,
    viewModel: CollabViewModel,
) {
    val project = projectId?.let { id -> state.nodeProjects.firstOrNull { it.id == id } }
    var initialized by rememberSaveable(projectId) { mutableStateOf(projectId == null) }
    var idInput by rememberSaveable(projectId) { mutableStateOf("") }
    var name by rememberSaveable(projectId) { mutableStateOf("") }
    var root by rememberSaveable(projectId) { mutableStateOf("") }
    var maxWorkers by rememberSaveable(projectId) { mutableStateOf("2") }
    var revision by rememberSaveable(projectId) { mutableStateOf<Int?>(null) }
    var validationError by rememberSaveable(projectId) { mutableStateOf<Int?>(null) }
    var showDeleteConfirm by rememberSaveable(projectId) { mutableStateOf(false) }

    LaunchedEffect(projectId, project?.revision) {
        if (project == null) return@LaunchedEffect
        if (!initialized) {
            idInput = project.id
            name = project.name
            root = project.root
            maxWorkers = project.maxWorkers.toString()
            revision = project.revision
            initialized = true
        } else if (revision != project.revision) {
            revision = project.revision
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .testTag("node_project_edit_screen"),
    ) {
        CollabBackBar(
            title = stringResource(
                if (projectId == null) {
                    R.string.node_project_edit_title_new
                } else {
                    R.string.node_project_edit_title
                },
            ),
            onBack = { viewModel.back() },
        )
        if (projectId != null && project == null) {
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
            ) {
                CircularProgressIndicator(
                    modifier = Modifier
                        .align(Alignment.Center)
                        .size(26.dp),
                    strokeWidth = 2.4.dp,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
        } else {
            Column(
                modifier = Modifier
                    .weight(1f)
                    .align(Alignment.CenterHorizontally)
                    .widthIn(max = 640.dp)
                    .fillMaxWidth()
                    .bottomBarAndImePadding()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                if (projectId != null && revision != null) {
                    Text(
                        text = stringResource(R.string.node_project_revision, revision ?: 0),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 4.dp),
                    )
                }
                OutlinedTextField(
                    value = idInput,
                    onValueChange = {
                        idInput = it
                        validationError = null
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("node_project_id_input"),
                    label = { Text(stringResource(R.string.node_project_id_label)) },
                    singleLine = true,
                    enabled = projectId == null,
                    shape = CollabFieldShape,
                    colors = collabTextFieldColors(),
                )
                OutlinedTextField(
                    value = name,
                    onValueChange = {
                        name = it
                        validationError = null
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("node_project_name_input"),
                    label = { Text(stringResource(R.string.node_project_name_label)) },
                    singleLine = true,
                    shape = CollabFieldShape,
                    colors = collabTextFieldColors(),
                )
                OutlinedTextField(
                    value = root,
                    onValueChange = {
                        root = it
                        validationError = null
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("node_project_root_input"),
                    label = { Text(stringResource(R.string.node_project_root_label)) },
                    singleLine = true,
                    shape = CollabFieldShape,
                    colors = collabTextFieldColors(),
                )
                OutlinedTextField(
                    value = maxWorkers,
                    onValueChange = {
                        maxWorkers = it
                        validationError = null
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("node_project_max_workers_input"),
                    label = { Text(stringResource(R.string.node_project_max_workers_label)) },
                    singleLine = true,
                    shape = CollabFieldShape,
                    colors = collabTextFieldColors(),
                )
                validationError?.let { errorRes ->
                    BannerMessage(text = stringResource(errorRes), isError = true)
                }
                CollabPrimaryButton(
                    text = stringResource(R.string.action_save),
                    onClick = {
                        val cleanId = idInput.trim()
                        val cleanName = name.trim()
                        val cleanRoot = root.trim()
                        val workers = maxWorkers.trim().toIntOrNull()
                        when {
                            cleanId.isEmpty() || cleanName.isEmpty() || cleanRoot.isEmpty() ->
                                validationError = R.string.node_project_required

                            workers == null || workers < 1 ->
                                validationError = R.string.node_project_invalid_workers

                            else -> {
                                validationError = null
                                viewModel.saveNodeProject(
                                    projectId = projectId,
                                    draft = ProjectWriteRequest(
                                        id = cleanId,
                                        name = cleanName,
                                        root = cleanRoot,
                                        maxWorkers = workers,
                                        revision = if (projectId == null) {
                                            null
                                        } else {
                                            revision ?: project?.revision
                                        },
                                    ),
                                ) {
                                    viewModel.back()
                                }
                            }
                        }
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("node_project_save_button"),
                )
                if (projectId != null && project != null) {
                    CollabSecondaryButton(
                        text = stringResource(R.string.node_project_delete_action),
                        onClick = { showDeleteConfirm = true },
                        destructive = true,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("node_project_delete_button"),
                    )
                }
                Spacer(Modifier.height(8.dp))
            }
        }
    }

    if (showDeleteConfirm && projectId != null && project != null) {
        AlertDialog(
            onDismissRequest = { showDeleteConfirm = false },
            title = { Text(stringResource(R.string.node_project_delete_confirm_title)) },
            text = { Text(stringResource(R.string.node_project_delete_confirm_message)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        showDeleteConfirm = false
                        viewModel.deleteNodeProject(
                            projectId = projectId,
                            revision = revision ?: project.revision,
                        ) {
                            viewModel.back()
                        }
                    },
                    modifier = Modifier.testTag("node_project_delete_confirm"),
                ) {
                    Text(
                        text = stringResource(R.string.node_project_delete_confirm_action),
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            },
            dismissButton = {
                TextButton(onClick = { showDeleteConfirm = false }) {
                    Text(stringResource(R.string.action_cancel))
                }
            },
        )
    }
}

@Composable
fun NodeModelsScreen(
    state: CollabUiState,
    viewModel: CollabViewModel,
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .testTag("node_models_screen"),
    ) {
        CollabBackBar(
            title = stringResource(R.string.node_models_title),
            onBack = { viewModel.back() },
            actions = {
                IconButton(
                    onClick = { viewModel.loadNodeModels() },
                    modifier = Modifier
                        .size(48.dp)
                        .testTag("node_models_refresh"),
                ) {
                    Icon(
                        imageVector = Icons.Default.Refresh,
                        contentDescription = stringResource(R.string.node_refresh_description),
                        tint = MaterialTheme.colorScheme.onBackground,
                    )
                }
                IconButton(
                    onClick = { viewModel.navigate(AppRoute.NodeModelEdit(null)) },
                    modifier = Modifier
                        .size(48.dp)
                        .testTag("node_model_add"),
                ) {
                    Icon(
                        imageVector = Icons.Default.Add,
                        contentDescription = stringResource(R.string.node_model_new),
                        tint = MaterialTheme.colorScheme.onBackground,
                    )
                }
            },
        )
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
        ) {
            when {
                state.nodeModelsLoading && state.nodeModels.isEmpty() -> {
                    CircularProgressIndicator(
                        modifier = Modifier
                            .align(Alignment.Center)
                            .size(26.dp),
                        strokeWidth = 2.4.dp,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }

                state.nodeModels.isEmpty() -> {
                    EmptyNodeMessage(
                        text = stringResource(R.string.node_models_empty),
                        modifier = Modifier.align(Alignment.Center),
                    )
                }

                else -> {
                    LazyColumn(
                        modifier = Modifier
                            .align(Alignment.TopCenter)
                            .widthIn(max = 720.dp)
                            .fillMaxSize()
                            .navigationBarsPadding(),
                        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        items(items = state.nodeModels, key = { it.alias }) { model ->
                            NodeModelRow(
                                model = model,
                                onClick = {
                                    viewModel.navigate(AppRoute.NodeModelEdit(model.alias))
                                },
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun NodeModelRow(
    model: NodeModel,
    onClick: () -> Unit,
) {
    QuietCard(
        modifier = Modifier
            .testTag("node_model_row_${model.alias}")
            .clickable(role = Role.Button, onClick = onClick),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 13.dp),
            verticalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = model.name.ifBlank { model.alias },
                    style = MaterialTheme.typography.titleSmall,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.weight(1f),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    text = stringResource(R.string.node_model_revision, model.revision),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Text(
                text = "${model.alias} · ${model.provider} · ${model.modelId}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            val efforts = model.efforts.joinToString(" / ").ifBlank {
                stringResource(R.string.worker_none)
            }
            val defaultEffort = model.defaultEffort.takeIf { it.isNotBlank() }?.let { " · $it" }.orEmpty()
            Text(
                text = stringResource(R.string.settings_models_efforts, efforts) + defaultEffort,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
fun NodeModelEditScreen(
    alias: String?,
    state: CollabUiState,
    viewModel: CollabViewModel,
) {
    val model = alias?.let { value -> state.nodeModels.firstOrNull { it.alias == value } }
    var initialized by rememberSaveable(alias) { mutableStateOf(alias == null) }
    var aliasInput by rememberSaveable(alias) { mutableStateOf("") }
    var name by rememberSaveable(alias) { mutableStateOf("") }
    var provider by rememberSaveable(alias) { mutableStateOf("") }
    var modelId by rememberSaveable(alias) { mutableStateOf("") }
    var effortsInput by rememberSaveable(alias) { mutableStateOf("") }
    var defaultEffort by rememberSaveable(alias) { mutableStateOf("") }
    var revision by rememberSaveable(alias) { mutableStateOf<Int?>(null) }
    var validationError by rememberSaveable(alias) { mutableStateOf<Int?>(null) }
    var showDeleteConfirm by rememberSaveable(alias) { mutableStateOf(false) }

    LaunchedEffect(alias, model?.revision) {
        if (model == null) return@LaunchedEffect
        if (!initialized) {
            aliasInput = model.alias
            name = model.name
            provider = model.provider
            modelId = model.modelId
            effortsInput = model.efforts.joinToString(", ")
            defaultEffort = model.defaultEffort
            revision = model.revision
            initialized = true
        } else if (revision != model.revision) {
            revision = model.revision
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .testTag("node_model_edit_screen"),
    ) {
        CollabBackBar(
            title = stringResource(
                if (alias == null) {
                    R.string.node_model_edit_title_new
                } else {
                    R.string.node_model_edit_title
                },
            ),
            onBack = { viewModel.back() },
        )
        if (alias != null && model == null) {
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
            ) {
                CircularProgressIndicator(
                    modifier = Modifier
                        .align(Alignment.Center)
                        .size(26.dp),
                    strokeWidth = 2.4.dp,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
        } else {
            Column(
                modifier = Modifier
                    .weight(1f)
                    .align(Alignment.CenterHorizontally)
                    .widthIn(max = 640.dp)
                    .fillMaxWidth()
                    .bottomBarAndImePadding()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                if (alias != null && revision != null) {
                    Text(
                        text = stringResource(R.string.node_model_revision, revision ?: 0),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 4.dp),
                    )
                }
                OutlinedTextField(
                    value = aliasInput,
                    onValueChange = {
                        aliasInput = it
                        validationError = null
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("node_model_alias_input"),
                    label = { Text(stringResource(R.string.node_model_alias_label)) },
                    singleLine = true,
                    enabled = alias == null,
                    shape = CollabFieldShape,
                    colors = collabTextFieldColors(),
                )
                OutlinedTextField(
                    value = name,
                    onValueChange = {
                        name = it
                        validationError = null
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("node_model_name_input"),
                    label = { Text(stringResource(R.string.node_model_name_label)) },
                    singleLine = true,
                    shape = CollabFieldShape,
                    colors = collabTextFieldColors(),
                )
                OutlinedTextField(
                    value = provider,
                    onValueChange = {
                        provider = it
                        validationError = null
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("node_model_provider_input"),
                    label = { Text(stringResource(R.string.node_model_provider_label)) },
                    singleLine = true,
                    shape = CollabFieldShape,
                    colors = collabTextFieldColors(),
                )
                OutlinedTextField(
                    value = modelId,
                    onValueChange = {
                        modelId = it
                        validationError = null
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("node_model_model_id_input"),
                    label = { Text(stringResource(R.string.node_model_model_id_label)) },
                    singleLine = true,
                    shape = CollabFieldShape,
                    colors = collabTextFieldColors(),
                )
                OutlinedTextField(
                    value = effortsInput,
                    onValueChange = {
                        effortsInput = it
                        validationError = null
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("node_model_efforts_input"),
                    label = { Text(stringResource(R.string.node_model_efforts_label)) },
                    supportingText = {
                        Text(stringResource(R.string.node_model_efforts_hint))
                    },
                    singleLine = true,
                    shape = CollabFieldShape,
                    colors = collabTextFieldColors(),
                )
                OutlinedTextField(
                    value = defaultEffort,
                    onValueChange = {
                        defaultEffort = it
                        validationError = null
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("node_model_default_effort_input"),
                    label = { Text(stringResource(R.string.node_model_default_effort_label)) },
                    supportingText = {
                        Text(stringResource(R.string.node_model_default_effort_hint))
                    },
                    singleLine = true,
                    shape = CollabFieldShape,
                    colors = collabTextFieldColors(),
                )
                validationError?.let { errorRes ->
                    BannerMessage(text = stringResource(errorRes), isError = true)
                }
                CollabPrimaryButton(
                    text = stringResource(R.string.action_save),
                    onClick = {
                        val cleanAlias = aliasInput.trim()
                        val cleanName = name.trim()
                        val cleanProvider = provider.trim()
                        val cleanModelId = modelId.trim()
                        val efforts = effortsInput.split(',')
                            .map { it.trim() }
                            .filter { it.isNotEmpty() }
                        val cleanDefault = defaultEffort.trim()
                        when {
                            cleanAlias.isEmpty() || cleanName.isEmpty() ||
                                cleanProvider.isEmpty() || cleanModelId.isEmpty() ->
                                validationError = R.string.node_model_required

                            cleanDefault.isNotEmpty() && cleanDefault !in efforts ->
                                validationError = R.string.node_model_default_effort_invalid

                            else -> {
                                validationError = null
                                viewModel.saveNodeModel(
                                    alias = alias,
                                    draft = ModelWriteRequest(
                                        alias = cleanAlias,
                                        name = cleanName,
                                        provider = cleanProvider,
                                        modelId = cleanModelId,
                                        efforts = efforts,
                                        defaultEffort = cleanDefault,
                                        revision = if (alias == null) {
                                            null
                                        } else {
                                            revision ?: model?.revision
                                        },
                                    ),
                                ) {
                                    viewModel.back()
                                }
                            }
                        }
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("node_model_save_button"),
                )
                if (alias != null && model != null) {
                    CollabSecondaryButton(
                        text = stringResource(R.string.node_model_delete_action),
                        onClick = { showDeleteConfirm = true },
                        destructive = true,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("node_model_delete_button"),
                    )
                }
                Spacer(Modifier.height(8.dp))
            }
        }
    }

    if (showDeleteConfirm && alias != null && model != null) {
        AlertDialog(
            onDismissRequest = { showDeleteConfirm = false },
            title = { Text(stringResource(R.string.node_model_delete_confirm_title)) },
            text = { Text(stringResource(R.string.node_model_delete_confirm_message)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        showDeleteConfirm = false
                        viewModel.deleteNodeModel(
                            alias = alias,
                            revision = revision ?: model.revision,
                        ) {
                            viewModel.back()
                        }
                    },
                    modifier = Modifier.testTag("node_model_delete_confirm"),
                ) {
                    Text(
                        text = stringResource(R.string.node_model_delete_confirm_action),
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            },
            dismissButton = {
                TextButton(onClick = { showDeleteConfirm = false }) {
                    Text(stringResource(R.string.action_cancel))
                }
            },
        )
    }
}

@Composable
fun NodeProvidersScreen(
    state: CollabUiState,
    viewModel: CollabViewModel,
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .testTag("node_providers_screen"),
    ) {
        CollabBackBar(
            title = stringResource(R.string.node_providers_title),
            onBack = { viewModel.back() },
            actions = {
                IconButton(
                    onClick = { viewModel.loadNodeProviders() },
                    modifier = Modifier
                        .size(48.dp)
                        .testTag("node_providers_refresh"),
                ) {
                    Icon(
                        imageVector = Icons.Default.Refresh,
                        contentDescription = stringResource(R.string.node_refresh_description),
                        tint = MaterialTheme.colorScheme.onBackground,
                    )
                }
            },
        )
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
        ) {
            when {
                state.nodeProvidersLoading && state.nodeProviders.isEmpty() -> {
                    CircularProgressIndicator(
                        modifier = Modifier
                            .align(Alignment.Center)
                            .size(26.dp),
                        strokeWidth = 2.4.dp,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }

                state.nodeProviders.isEmpty() -> {
                    EmptyNodeMessage(
                        text = stringResource(R.string.node_providers_empty),
                        modifier = Modifier.align(Alignment.Center),
                    )
                }

                else -> {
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
                        Text(
                            text = stringResource(R.string.node_provider_write_only_note),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = 4.dp),
                        )
                        state.nodeProviders.forEach { provider ->
                            ProviderKeyCard(provider = provider, viewModel = viewModel)
                        }
                        Spacer(Modifier.height(8.dp))
                    }
                }
            }
        }
    }
}

@Composable
private fun ProviderKeyCard(
    provider: NodeProvider,
    viewModel: CollabViewModel,
) {
    // Never rememberSaveable: provider API keys stay ephemeral and are cleared on success.
    var key by remember(provider.id) { mutableStateOf("") }
    QuietCard(modifier = Modifier.testTag("node_provider_card_${provider.id}")) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Text(
                        text = provider.name.ifBlank { provider.id },
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Text(
                        text = provider.id,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Text(
                    text = stringResource(
                        if (provider.configured) {
                            R.string.node_provider_configured
                        } else {
                            R.string.node_provider_not_configured
                        },
                    ),
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = if (provider.configured) {
                        MaterialTheme.colorScheme.primary
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                    modifier = Modifier.testTag("node_provider_status_${provider.id}"),
                )
            }
            OutlinedTextField(
                value = key,
                onValueChange = { key = it },
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("node_provider_key_${provider.id}"),
                label = { Text(stringResource(R.string.node_provider_key_label)) },
                placeholder = { Text(stringResource(R.string.node_provider_key_hint)) },
                singleLine = true,
                visualTransformation = PasswordVisualTransformation(),
                shape = CollabFieldShape,
                colors = collabTextFieldColors(),
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                CollabPrimaryButton(
                    text = stringResource(R.string.node_provider_save_action),
                    onClick = {
                        viewModel.saveNodeProviderKey(provider.id, key) {
                            key = ""
                        }
                    },
                    enabled = key.isNotBlank(),
                    modifier = Modifier
                        .weight(1f)
                        .testTag("node_provider_save_${provider.id}"),
                )
                CollabSecondaryButton(
                    text = stringResource(R.string.node_provider_clear_action),
                    onClick = { viewModel.clearNodeProviderKey(provider.id) },
                    enabled = provider.configured,
                    modifier = Modifier
                        .weight(1f)
                        .testTag("node_provider_clear_${provider.id}"),
                )
            }
        }
    }
}

@Composable
fun NodeConfigScreen(
    state: CollabUiState,
    viewModel: CollabViewModel,
) {
    val settings = state.nodeSettings
    var initializedRevision by rememberSaveable { mutableStateOf<Int?>(null) }
    var nodeName by rememberSaveable { mutableStateOf("") }
    var publicOrigin by rememberSaveable { mutableStateOf("") }
    var limitsDraft by rememberSaveable(stateSaver = NodeLimitsSaver) {
        mutableStateOf(NodeLimits())
    }
    var advancedExpanded by rememberSaveable { mutableStateOf(false) }
    var validationError by remember { mutableStateOf<Int?>(null) }

    LaunchedEffect(settings?.revision) {
        val current = settings ?: return@LaunchedEffect
        if (initializedRevision != current.revision) {
            nodeName = current.nodeName
            publicOrigin = current.publicOrigin
            limitsDraft = current.limits
            initializedRevision = current.revision
            validationError = null
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .testTag("node_config_screen"),
    ) {
        CollabBackBar(
            title = stringResource(R.string.node_config_title),
            onBack = { viewModel.back() },
            actions = {
                IconButton(
                    onClick = { viewModel.loadNodeSettings() },
                    modifier = Modifier
                        .size(48.dp)
                        .testTag("node_config_refresh"),
                ) {
                    Icon(
                        imageVector = Icons.Default.Refresh,
                        contentDescription = stringResource(R.string.node_refresh_description),
                        tint = MaterialTheme.colorScheme.onBackground,
                    )
                }
            },
        )
        if (settings == null) {
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
            ) {
                CircularProgressIndicator(
                    modifier = Modifier
                        .align(Alignment.Center)
                        .size(26.dp),
                    strokeWidth = 2.4.dp,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
        } else {
            Column(
                modifier = Modifier
                    .weight(1f)
                    .align(Alignment.CenterHorizontally)
                    .widthIn(max = 640.dp)
                    .fillMaxWidth()
                    .bottomBarAndImePadding()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                QuietCard {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        OutlinedTextField(
                            value = nodeName,
                            onValueChange = {
                                nodeName = it
                                validationError = null
                            },
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("node_config_node_name"),
                            label = { Text(stringResource(R.string.node_config_node_name_label)) },
                            singleLine = true,
                            shape = CollabFieldShape,
                            colors = collabTextFieldColors(),
                        )
                        OutlinedTextField(
                            value = publicOrigin,
                            onValueChange = {
                                publicOrigin = it
                                validationError = null
                            },
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("node_config_public_origin"),
                            label = { Text(stringResource(R.string.node_config_public_origin_label)) },
                            supportingText = {
                                Text(stringResource(R.string.node_config_public_origin_hint))
                            },
                            singleLine = true,
                            shape = CollabFieldShape,
                            colors = collabTextFieldColors(),
                        )
                    }
                }

                QuietCard {
                    Column {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable(role = Role.Button) {
                                    advancedExpanded = !advancedExpanded
                                }
                                .padding(horizontal = 16.dp, vertical = 12.dp)
                                .testTag("node_config_advanced_toggle"),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(
                                modifier = Modifier.weight(1f),
                                verticalArrangement = Arrangement.spacedBy(2.dp),
                            ) {
                                Text(
                                    text = stringResource(R.string.node_config_advanced_title),
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.SemiBold,
                                    color = MaterialTheme.colorScheme.onSurface,
                                )
                                Text(
                                    text = stringResource(R.string.node_config_advanced_summary),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            Spacer(Modifier.width(8.dp))
                            Text(
                                text = stringResource(
                                    if (advancedExpanded) {
                                        R.string.node_config_advanced_hide
                                    } else {
                                        R.string.node_config_advanced_show
                                    },
                                ),
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.primary,
                                fontWeight = FontWeight.SemiBold,
                            )
                        }
                        if (advancedExpanded) {
                            LimitGroups(
                                limits = limitsDraft,
                                resetKey = initializedRevision ?: 0,
                                onChange = {
                                    limitsDraft = it
                                    validationError = null
                                },
                            )
                        }
                    }
                }

                validationError?.let { errorRes ->
                    BannerMessage(text = stringResource(errorRes), isError = true)
                }
                CollabPrimaryButton(
                    text = stringResource(R.string.node_config_save_action),
                    onClick = {
                        val cleanName = nodeName.trim()
                        val cleanOrigin = publicOrigin.trim()
                        if (cleanName.isEmpty() || cleanOrigin.isEmpty()) {
                            validationError = R.string.node_config_required
                        } else {
                            validationError = null
                            viewModel.saveNodeSettings(cleanName, cleanOrigin, limitsDraft)
                        }
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("node_config_save_button"),
                )

                SectionTitle(stringResource(R.string.node_config_runtime_title))
                QuietCard {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        RuntimeDetail(
                            text = stringResource(
                                R.string.node_config_runtime_version,
                                settings.version.ifBlank { "—" },
                            ),
                            tag = "node_config_runtime_version",
                        )
                        RuntimeDetail(
                            text = stringResource(
                                R.string.node_config_runtime_listen,
                                settings.listen.ifBlank { "—" },
                            ),
                            tag = "node_config_runtime_listen",
                        )
                        RuntimeDetail(
                            text = stringResource(
                                R.string.node_config_runtime_data_dir,
                                settings.dataDir.ifBlank { "—" },
                            ),
                            tag = "node_config_runtime_data_dir",
                        )
                        RuntimeDetail(
                            text = stringResource(
                                R.string.node_config_runtime_started_at,
                                settings.startedAt.ifBlank { "—" },
                            ),
                            tag = "node_config_runtime_started_at",
                        )
                    }
                }
                Spacer(Modifier.height(8.dp))
            }
        }
    }
}

private val NodeLimitsSaver = listSaver<NodeLimits, Long>(
    save = { limits ->
        listOf(
            limits.maxActiveWorkers.toLong(),
            limits.maxRequestBytes,
            limits.maxBriefBytes,
            limits.maxMessageBytes,
            limits.maxPromptBytes,
            limits.maxReadBytes,
            limits.maxReadLines.toLong(),
            limits.maxReadFileBytes,
            limits.maxDirectoryEntries.toLong(),
            limits.eventRetention.toLong(),
            limits.eventReplayLimit.toLong(),
            limits.pairingCodeTTLSeconds.toLong(),
            limits.toolTimeoutSeconds.toLong(),
            limits.abortGraceSeconds.toLong(),
            limits.logRetention.toLong(),
            limits.maxDevices.toLong(),
            limits.maxProfiles.toLong(),
        )
    },
    restore = { values ->
        NodeLimits(
            maxActiveWorkers = values[0].toInt(),
            maxRequestBytes = values[1],
            maxBriefBytes = values[2],
            maxMessageBytes = values[3],
            maxPromptBytes = values[4],
            maxReadBytes = values[5],
            maxReadLines = values[6].toInt(),
            maxReadFileBytes = values[7],
            maxDirectoryEntries = values[8].toInt(),
            eventRetention = values[9].toInt(),
            eventReplayLimit = values[10].toInt(),
            pairingCodeTTLSeconds = values[11].toInt(),
            toolTimeoutSeconds = values[12].toInt(),
            abortGraceSeconds = values[13].toInt(),
            logRetention = values[14].toInt(),
            maxDevices = values[15].toInt(),
            maxProfiles = values[16].toInt(),
        )
    },
)

@Composable
private fun LimitGroups(
    limits: NodeLimits,
    resetKey: Int,
    onChange: (NodeLimits) -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 4.dp)
            .testTag("node_config_advanced"),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        LimitGroupTitle(stringResource(R.string.node_limits_group_workers_requests))
        LimitTextField(
            label = stringResource(R.string.node_limit_max_active_workers),
            value = limits.maxActiveWorkers.toString(),
            resetKey = resetKey,
            testTag = "node_limit_max_active_workers",
            onValueChange = { raw ->
                raw.trim().toIntOrNull()?.let { onChange(limits.copy(maxActiveWorkers = it)) }
            },
        )
        LimitTextField(
            label = stringResource(R.string.node_limit_max_request_bytes),
            value = limits.maxRequestBytes.toString(),
            resetKey = resetKey,
            testTag = "node_limit_max_request_bytes",
            onValueChange = { raw ->
                raw.trim().toLongOrNull()?.let { onChange(limits.copy(maxRequestBytes = it)) }
            },
        )
        LimitTextField(
            label = stringResource(R.string.node_limit_max_brief_bytes),
            value = limits.maxBriefBytes.toString(),
            resetKey = resetKey,
            testTag = "node_limit_max_brief_bytes",
            onValueChange = { raw ->
                raw.trim().toLongOrNull()?.let { onChange(limits.copy(maxBriefBytes = it)) }
            },
        )
        LimitTextField(
            label = stringResource(R.string.node_limit_max_message_bytes),
            value = limits.maxMessageBytes.toString(),
            resetKey = resetKey,
            testTag = "node_limit_max_message_bytes",
            onValueChange = { raw ->
                raw.trim().toLongOrNull()?.let { onChange(limits.copy(maxMessageBytes = it)) }
            },
        )
        LimitTextField(
            label = stringResource(R.string.node_limit_max_prompt_bytes),
            value = limits.maxPromptBytes.toString(),
            resetKey = resetKey,
            testTag = "node_limit_max_prompt_bytes",
            onValueChange = { raw ->
                raw.trim().toLongOrNull()?.let { onChange(limits.copy(maxPromptBytes = it)) }
            },
        )

        LimitGroupTitle(stringResource(R.string.node_limits_group_reads_tools))
        LimitTextField(
            label = stringResource(R.string.node_limit_max_read_bytes),
            value = limits.maxReadBytes.toString(),
            resetKey = resetKey,
            testTag = "node_limit_max_read_bytes",
            onValueChange = { raw ->
                raw.trim().toLongOrNull()?.let { onChange(limits.copy(maxReadBytes = it)) }
            },
        )
        LimitTextField(
            label = stringResource(R.string.node_limit_max_read_lines),
            value = limits.maxReadLines.toString(),
            resetKey = resetKey,
            testTag = "node_limit_max_read_lines",
            onValueChange = { raw ->
                raw.trim().toIntOrNull()?.let { onChange(limits.copy(maxReadLines = it)) }
            },
        )
        LimitTextField(
            label = stringResource(R.string.node_limit_max_read_file_bytes),
            value = limits.maxReadFileBytes.toString(),
            resetKey = resetKey,
            testTag = "node_limit_max_read_file_bytes",
            onValueChange = { raw ->
                raw.trim().toLongOrNull()?.let { onChange(limits.copy(maxReadFileBytes = it)) }
            },
        )
        LimitTextField(
            label = stringResource(R.string.node_limit_max_directory_entries),
            value = limits.maxDirectoryEntries.toString(),
            resetKey = resetKey,
            testTag = "node_limit_max_directory_entries",
            onValueChange = { raw ->
                raw.trim().toIntOrNull()?.let { onChange(limits.copy(maxDirectoryEntries = it)) }
            },
        )
        LimitTextField(
            label = stringResource(R.string.node_limit_tool_timeout_seconds),
            value = limits.toolTimeoutSeconds.toString(),
            resetKey = resetKey,
            testTag = "node_limit_tool_timeout_seconds",
            onValueChange = { raw ->
                raw.trim().toIntOrNull()?.let { onChange(limits.copy(toolTimeoutSeconds = it)) }
            },
        )
        LimitTextField(
            label = stringResource(R.string.node_limit_abort_grace_seconds),
            value = limits.abortGraceSeconds.toString(),
            resetKey = resetKey,
            testTag = "node_limit_abort_grace_seconds",
            onValueChange = { raw ->
                raw.trim().toIntOrNull()?.let { onChange(limits.copy(abortGraceSeconds = it)) }
            },
        )

        LimitGroupTitle(stringResource(R.string.node_limits_group_events))
        LimitTextField(
            label = stringResource(R.string.node_limit_event_retention),
            value = limits.eventRetention.toString(),
            resetKey = resetKey,
            testTag = "node_limit_event_retention",
            onValueChange = { raw ->
                raw.trim().toIntOrNull()?.let { onChange(limits.copy(eventRetention = it)) }
            },
        )
        LimitTextField(
            label = stringResource(R.string.node_limit_event_replay_limit),
            value = limits.eventReplayLimit.toString(),
            resetKey = resetKey,
            testTag = "node_limit_event_replay_limit",
            onValueChange = { raw ->
                raw.trim().toIntOrNull()?.let { onChange(limits.copy(eventReplayLimit = it)) }
            },
        )
        LimitTextField(
            label = stringResource(R.string.node_limit_pairing_code_ttl_seconds),
            value = limits.pairingCodeTTLSeconds.toString(),
            resetKey = resetKey,
            testTag = "node_limit_pairing_code_ttl_seconds",
            onValueChange = { raw ->
                raw.trim().toIntOrNull()?.let { onChange(limits.copy(pairingCodeTTLSeconds = it)) }
            },
        )
        LimitTextField(
            label = stringResource(R.string.node_limit_log_retention),
            value = limits.logRetention.toString(),
            resetKey = resetKey,
            testTag = "node_limit_log_retention",
            onValueChange = { raw ->
                raw.trim().toIntOrNull()?.let { onChange(limits.copy(logRetention = it)) }
            },
        )

        LimitGroupTitle(stringResource(R.string.node_limits_group_limits))
        LimitTextField(
            label = stringResource(R.string.node_limit_max_devices),
            value = limits.maxDevices.toString(),
            resetKey = resetKey,
            testTag = "node_limit_max_devices",
            onValueChange = { raw ->
                raw.trim().toIntOrNull()?.let { onChange(limits.copy(maxDevices = it)) }
            },
        )
        LimitTextField(
            label = stringResource(R.string.node_limit_max_profiles),
            value = limits.maxProfiles.toString(),
            resetKey = resetKey,
            testTag = "node_limit_max_profiles",
            onValueChange = { raw ->
                raw.trim().toIntOrNull()?.let { onChange(limits.copy(maxProfiles = it)) }
            },
        )
    }
}

@Composable
private fun LimitGroupTitle(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        fontWeight = FontWeight.SemiBold,
        modifier = Modifier.padding(top = 4.dp),
    )
}

@Composable
private fun LimitTextField(
    label: String,
    value: String,
    resetKey: Int,
    onValueChange: (String) -> Unit,
    testTag: String,
) {
    var text by rememberSaveable(testTag, resetKey) { mutableStateOf(value) }
    OutlinedTextField(
        value = text,
        onValueChange = {
            text = it
            onValueChange(it)
        },
        modifier = Modifier
            .fillMaxWidth()
            .testTag(testTag),
        label = { Text(label) },
        singleLine = true,
        shape = CollabFieldShape,
        colors = collabTextFieldColors(),
    )
}

@Composable
private fun RuntimeDetail(text: String, tag: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier
            .fillMaxWidth()
            .testTag(tag),
    )
}

@Composable
fun NodeDevicesScreen(
    state: CollabUiState,
    viewModel: CollabViewModel,
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .testTag("node_devices_screen"),
    ) {
        CollabBackBar(
            title = stringResource(R.string.node_devices_title),
            onBack = { viewModel.back() },
            actions = {
                IconButton(
                    onClick = { viewModel.loadNodeDevices() },
                    modifier = Modifier
                        .size(48.dp)
                        .testTag("node_devices_refresh"),
                ) {
                    Icon(
                        imageVector = Icons.Default.Refresh,
                        contentDescription = stringResource(R.string.node_refresh_description),
                        tint = MaterialTheme.colorScheme.onBackground,
                    )
                }
            },
        )
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
        ) {
            when {
                state.nodeDevicesLoading && state.nodeDevices.isEmpty() -> {
                    CircularProgressIndicator(
                        modifier = Modifier
                            .align(Alignment.Center)
                            .size(26.dp),
                        strokeWidth = 2.4.dp,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }

                state.nodeDevices.isEmpty() -> {
                    EmptyNodeMessage(
                        text = stringResource(R.string.node_devices_empty),
                        modifier = Modifier.align(Alignment.Center),
                    )
                }

                else -> {
                    LazyColumn(
                        modifier = Modifier
                            .align(Alignment.TopCenter)
                            .widthIn(max = 720.dp)
                            .fillMaxSize()
                            .navigationBarsPadding(),
                        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        items(items = state.nodeDevices, key = { it.id }) { device ->
                            QuietCard(modifier = Modifier.testTag("node_device_${device.id}")) {
                                Column(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 16.dp, vertical = 12.dp),
                                    verticalArrangement = Arrangement.spacedBy(3.dp),
                                ) {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Text(
                                            text = device.name.ifBlank { device.id },
                                            style = MaterialTheme.typography.titleSmall,
                                            fontWeight = FontWeight.SemiBold,
                                            color = MaterialTheme.colorScheme.onSurface,
                                            modifier = Modifier.weight(1f),
                                            maxLines = 2,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                        Spacer(Modifier.width(8.dp))
                                        val statusRes = when {
                                            device.revokedAt.isNotBlank() -> R.string.node_device_revoked
                                            device.connected -> R.string.node_device_connected
                                            else -> R.string.node_device_offline
                                        }
                                        Text(
                                            text = stringResource(statusRes),
                                            style = MaterialTheme.typography.labelSmall,
                                            color = if (device.connected && device.revokedAt.isBlank()) {
                                                MaterialTheme.colorScheme.primary
                                            } else {
                                                MaterialTheme.colorScheme.onSurfaceVariant
                                            },
                                        )
                                    }
                                    Text(
                                        text = stringResource(R.string.node_device_id, device.id),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                    if (device.createdAt.isNotBlank()) {
                                        Text(
                                            text = stringResource(
                                                R.string.node_device_created,
                                                device.createdAt,
                                            ),
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                    if (device.lastSeenAt.isNotBlank()) {
                                        Text(
                                            text = stringResource(
                                                R.string.node_device_last_seen,
                                                device.lastSeenAt,
                                            ),
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun NodeLogsScreen(
    state: CollabUiState,
    viewModel: CollabViewModel,
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .testTag("node_logs_screen"),
    ) {
        CollabBackBar(
            title = stringResource(R.string.node_logs_title),
            onBack = { viewModel.back() },
            actions = {
                IconButton(
                    onClick = { viewModel.loadNodeLogs() },
                    modifier = Modifier
                        .size(48.dp)
                        .testTag("node_logs_refresh"),
                ) {
                    Icon(
                        imageVector = Icons.Default.Refresh,
                        contentDescription = stringResource(R.string.node_refresh_description),
                        tint = MaterialTheme.colorScheme.onBackground,
                    )
                }
            },
        )
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
        ) {
            when {
                state.nodeLogsLoading && state.nodeLogs.isEmpty() -> {
                    CircularProgressIndicator(
                        modifier = Modifier
                            .align(Alignment.Center)
                            .size(26.dp),
                        strokeWidth = 2.4.dp,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }

                state.nodeLogs.isEmpty() -> {
                    EmptyNodeMessage(
                        text = stringResource(R.string.node_logs_empty),
                        modifier = Modifier.align(Alignment.Center),
                    )
                }

                else -> {
                    LazyColumn(
                        modifier = Modifier
                            .align(Alignment.TopCenter)
                            .widthIn(max = 720.dp)
                            .fillMaxSize()
                            .navigationBarsPadding(),
                        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        items(items = state.nodeLogs, key = { it.id }) { entry ->
                            QuietCard(modifier = Modifier.testTag("node_log_${entry.id}")) {
                                Column(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 16.dp, vertical = 11.dp),
                                    verticalArrangement = Arrangement.spacedBy(3.dp),
                                ) {
                                    Text(
                                        text = "${entry.level} · ${entry.source} · ${entry.ts}",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    Text(
                                        text = entry.message,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurface,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun EmptyNodeMessage(text: String, modifier: Modifier = Modifier) {
    Text(
        text = text,
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        textAlign = TextAlign.Center,
        modifier = modifier
            .widthIn(max = 320.dp)
            .padding(horizontal = 32.dp),
    )
}

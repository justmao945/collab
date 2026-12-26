package app.collab.ui

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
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
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material3.AlertDialog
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
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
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
import app.collab.db.DocumentEntity
import java.text.DateFormat
import java.util.Date

@Composable
fun DocumentsScreen(
    state: CollabUiState,
    viewModel: CollabViewModel,
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .testTag("documents_screen"),
    ) {
        CollabBackBar(
            title = stringResource(R.string.documents_title),
            onBack = { viewModel.back() },
            actions = {
                IconButton(
                    onClick = { viewModel.navigate(AppRoute.DocumentEditor(null)) },
                    modifier = Modifier
                        .size(48.dp)
                        .testTag("documents_new"),
                ) {
                    Icon(
                        imageVector = Icons.Default.Add,
                        contentDescription = stringResource(R.string.documents_new),
                        tint = MaterialTheme.colorScheme.onBackground,
                    )
                }
            },
        )
        if (!state.documentsLoaded && state.documents.isEmpty()) {
            Box(
                modifier = Modifier.fillMaxSize(),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = stringResource(R.string.document_loading),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        } else if (state.documents.isEmpty()) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .navigationBarsPadding(),
                contentAlignment = Alignment.Center,
            ) {
                Column(
                    modifier = Modifier
                        .widthIn(max = 340.dp)
                        .padding(horizontal = 32.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    EmptyDocumentsContent(
                        onNew = { viewModel.navigate(AppRoute.DocumentEditor(null)) },
                    )
                }
            }
        } else {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .navigationBarsPadding(),
            ) {
                LazyColumn(
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .widthIn(max = 720.dp)
                        .fillMaxSize()
                        .testTag("documents_list"),
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    items(items = state.documents, key = { it.id }) { doc ->
                        DocumentRow(
                            document = doc,
                            onClick = { viewModel.navigate(AppRoute.DocumentPreview(doc.id)) },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun EmptyDocumentsContent(onNew: () -> Unit) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Box(
            modifier = Modifier
                .size(60.dp)
                .clip(RoundedCornerShape(18.dp))
                .background(MaterialTheme.colorScheme.primaryContainer),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                painter = painterResource(R.drawable.ic_document),
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onPrimaryContainer,
                modifier = Modifier.size(26.dp),
            )
        }
        Spacer(Modifier.height(14.dp))
        Text(
            text = stringResource(R.string.documents_empty),
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = androidx.compose.ui.text.style.TextAlign.Center,
        )
        Spacer(Modifier.height(16.dp))
        CollabPrimaryButton(
            text = stringResource(R.string.documents_new),
            onClick = onNew,
            modifier = Modifier
                .widthIn(max = 240.dp)
                .fillMaxWidth()
                .testTag("documents_empty_new"),
        )
    }
}

@Composable
private fun DocumentRow(
    document: DocumentEntity,
    onClick: () -> Unit,
) {
    QuietCard(
        modifier = Modifier
            .testTag("document_row_${document.id}")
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
                    .size(38.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(MaterialTheme.colorScheme.primaryContainer),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    painter = painterResource(R.drawable.ic_document),
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onPrimaryContainer,
                    modifier = Modifier.size(19.dp),
                )
            }
            Spacer(Modifier.width(12.dp))
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(3.dp),
            ) {
                Text(
                    text = document.title,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = stringResource(R.string.document_meta, document.version) +
                        " · " + formatUpdated(document.updatedAt),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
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
fun DocumentPreviewScreen(
    documentId: String,
    state: CollabUiState,
    viewModel: CollabViewModel,
) {
    val document = state.documents.firstOrNull { it.id == documentId }
    var showDeleteConfirm by rememberSaveable { mutableStateOf(false) }
    val exportLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("text/markdown"),
    ) { uri: Uri? ->
        if (uri != null && document != null) {
            viewModel.exportMarkdown(uri, document.content)
        }
    }
    Column(
        modifier = Modifier
            .fillMaxSize()
            .testTag("document_preview_screen"),
    ) {
        CollabBackBar(
            title = stringResource(R.string.document_preview_title),
            onBack = { viewModel.back() },
            actions = {
                if (document != null) {
                    TextButton(
                        onClick = {
                            exportLauncher.launch(safeMarkdownFileName(document.title))
                        },
                        modifier = Modifier
                            .heightIn(min = 48.dp)
                            .testTag("document_export_button"),
                    ) {
                        Text(
                            text = stringResource(R.string.document_export_action),
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.primary,
                            fontWeight = FontWeight.Medium,
                            maxLines = 1,
                        )
                    }
                    IconButton(
                        onClick = { viewModel.navigate(AppRoute.DocumentEditor(document.id)) },
                        modifier = Modifier
                            .size(48.dp)
                            .testTag("document_edit_button"),
                    ) {
                        Icon(
                            imageVector = Icons.Default.Edit,
                            contentDescription = stringResource(R.string.document_edit_action),
                            tint = MaterialTheme.colorScheme.onBackground,
                        )
                    }
                    IconButton(
                        onClick = { showDeleteConfirm = true },
                        modifier = Modifier
                            .size(48.dp)
                            .testTag("document_delete_button"),
                    ) {
                        Icon(
                            imageVector = Icons.Default.Delete,
                            contentDescription = stringResource(R.string.document_delete_action),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            },
        )
        if (document == null) {
            Box(
                modifier = Modifier.fillMaxSize(),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = stringResource(R.string.document_not_found),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        } else {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .navigationBarsPadding(),
            ) {
                Column(
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .widthIn(max = 720.dp)
                        .fillMaxSize()
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = 16.dp, vertical = 10.dp),
                ) {
                    QuietCard {
                        Column(
                            modifier = Modifier.padding(horizontal = 18.dp, vertical = 16.dp),
                        ) {
                            val hasLeadingHeading = document.content.trimStart().startsWith("#")
                            if (!hasLeadingHeading && document.title.isNotBlank()) {
                                Text(
                                    text = document.title,
                                    style = MaterialTheme.typography.headlineSmall,
                                    fontSize = 21.sp,
                                    lineHeight = 28.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = MaterialTheme.colorScheme.onSurface,
                                )
                                Spacer(Modifier.height(6.dp))
                            }
                            Text(
                                text = stringResource(R.string.document_meta, document.version),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Spacer(Modifier.height(12.dp))
                            if (document.content.isBlank()) {
                                Text(
                                    text = stringResource(R.string.document_preview_empty),
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            } else {
                                MarkdownText(
                                    markdown = document.content,
                                    color = MaterialTheme.colorScheme.onSurface,
                                    fontSize = 15.sp,
                                )
                            }
                        }
                    }
                    Spacer(Modifier.height(20.dp))
                }
            }
        }
    }

    if (showDeleteConfirm && document != null) {
        AlertDialog(
            onDismissRequest = { showDeleteConfirm = false },
            title = { Text(stringResource(R.string.document_delete_confirm_title)) },
            text = {
                Text(stringResource(R.string.document_delete_confirm_message, document.title))
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showDeleteConfirm = false
                        viewModel.deleteDocument(document.id) {
                            viewModel.navigate(AppRoute.Documents)
                        }
                    },
                    modifier = Modifier.testTag("document_delete_confirm"),
                ) {
                    Text(
                        text = stringResource(R.string.document_delete_action),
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
fun DocumentEditorScreen(
    documentId: String?,
    state: CollabUiState,
    viewModel: CollabViewModel,
    onBottomBarHeightChanged: (Int) -> Unit = {},
) {
    val document = documentId?.let { id -> state.documents.firstOrNull { it.id == id } }
    var initialized by rememberSaveable(documentId) { mutableStateOf(documentId == null) }
    var title by rememberSaveable(documentId) { mutableStateOf("") }
    var content by rememberSaveable(documentId) { mutableStateOf("") }
    var expectedVersion by rememberSaveable(documentId) { mutableStateOf<Int?>(null) }
    var titleError by rememberSaveable(documentId) { mutableStateOf(false) }
    var showConflict by rememberSaveable(documentId) { mutableStateOf(false) }

    LaunchedEffect(documentId, document?.version) {
        if (!initialized && document != null) {
            title = document.title
            content = document.content
            expectedVersion = document.version
            initialized = true
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .testTag("document_editor_screen"),
    ) {
        CollabBackBar(
            title = stringResource(
                if (documentId == null) R.string.document_editor_title_new else R.string.document_editor_title_edit,
            ),
            onBack = { viewModel.back() },
        )
        when {
            documentId != null && document == null && !state.documentsLoaded -> {
                Box(
                    modifier = Modifier.fillMaxSize(),
                    contentAlignment = Alignment.Center,
                ) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text(
                            text = stringResource(R.string.document_loading),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }

            documentId != null && document == null -> {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .navigationBarsPadding(),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = stringResource(R.string.document_not_found),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            else -> {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .bottomBarAndImePadding(),
                ) {
                    Column(modifier = Modifier.fillMaxSize()) {
                        BoxWithConstraints(
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxWidth(),
                        ) {
                            val fieldHeight = maxOf(200.dp, maxHeight - 136.dp)
                            Column(
                                modifier = Modifier
                                    .align(Alignment.TopCenter)
                                    .widthIn(max = 720.dp)
                                    .fillMaxSize()
                                    .verticalScroll(rememberScrollState())
                                    .padding(horizontal = 16.dp, vertical = 8.dp),
                                verticalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                OutlinedTextField(
                                    value = title,
                                    onValueChange = {
                                        title = it
                                        if (titleError && it.isNotBlank()) titleError = false
                                    },
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .testTag("document_title_input"),
                                    label = { Text(stringResource(R.string.document_title_label)) },
                                    singleLine = true,
                                    isError = titleError,
                                    supportingText = if (titleError) {
                                        { Text(stringResource(R.string.document_title_required)) }
                                    } else {
                                        null
                                    },
                                    shape = CollabFieldShape,
                                    colors = collabTextFieldColors(),
                                )
                                OutlinedTextField(
                                    value = content,
                                    onValueChange = { content = it },
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(fieldHeight)
                                        .testTag("document_content_input"),
                                    label = { Text(stringResource(R.string.document_content_label)) },
                                    shape = CollabFieldShape,
                                    colors = collabTextFieldColors(),
                                )
                            }
                        }
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .onSizeChanged { onBottomBarHeightChanged(it.height) }
                                .padding(start = 16.dp, end = 16.dp, top = 6.dp, bottom = 10.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            CollabPrimaryButton(
                                text = stringResource(R.string.document_save_action),
                                onClick = {
                                    if (title.isBlank()) {
                                        titleError = true
                                    } else {
                                        viewModel.saveDocument(
                                            id = documentId,
                                            title = title,
                                            content = content,
                                            expectedVersion = expectedVersion,
                                            onSaved = { saved ->
                                                expectedVersion = saved.version
                                                initialized = true
                                                title = saved.title
                                                content = saved.content
                                                viewModel.navigate(AppRoute.DocumentPreview(saved.id))
                                            },
                                            onConflict = { showConflict = true },
                                        )
                                    }
                                },
                                modifier = Modifier
                                    .widthIn(max = 720.dp)
                                    .fillMaxWidth()
                                    .testTag("document_save_button"),
                            )
                        }
                    }
                }
            }
        }
    }

    if (showConflict) {
        val latest = documentId?.let { id -> state.documents.firstOrNull { it.id == id } }
        AlertDialog(
            onDismissRequest = { showConflict = false },
            title = { Text(stringResource(R.string.document_conflict_title)) },
            text = { Text(stringResource(R.string.document_conflict_message)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        showConflict = false
                        if (latest != null) {
                            title = latest.title
                            content = latest.content
                            expectedVersion = latest.version
                        }
                    },
                    modifier = Modifier.testTag("document_conflict_reload"),
                ) {
                    Text(stringResource(R.string.document_conflict_reload))
                }
            },
            dismissButton = {
                TextButton(onClick = { showConflict = false }) {
                    Text(stringResource(R.string.action_cancel))
                }
            },
        )
    }
}

private fun safeMarkdownFileName(title: String): String {
    val base = title.trim().ifBlank { "document" }
        .replace(Regex("""[\\/:*?"<>|]"""), "_")
        .take(80)
    return if (base.endsWith(".md", ignoreCase = true)) base else "$base.md"
}

private fun formatUpdated(epochMs: Long): String {
    return runCatching {
        DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(epochMs))
    }.getOrDefault(epochMs.toString())
}

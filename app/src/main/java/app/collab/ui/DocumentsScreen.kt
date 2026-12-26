package app.collab.ui

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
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
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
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
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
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
                    modifier = Modifier.testTag("documents_new"),
                ) {
                    Icon(
                        imageVector = Icons.Default.Add,
                        contentDescription = stringResource(R.string.documents_new),
                        tint = MaterialTheme.colorScheme.onBackground,
                    )
                }
            },
        )
        if (state.documents.isEmpty()) {
            Box(
                modifier = Modifier.fillMaxSize(),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = stringResource(R.string.documents_empty),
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

@Composable
private fun DocumentRow(
    document: DocumentEntity,
    onClick: () -> Unit,
) {
    QuietCard(
        modifier = Modifier
            .testTag("document_row_${document.id}")
            .clickable(onClick = onClick),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 14.dp),
        ) {
            Text(
                text = document.title,
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.height(4.dp))
            Text(
                text = stringResource(R.string.document_meta, document.version) +
                    " · " + formatUpdated(document.updatedAt),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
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
            title = document?.title ?: stringResource(R.string.document_preview_title),
            onBack = { viewModel.back() },
            actions = {
                if (document != null) {
                    TextButton(
                        onClick = {
                            exportLauncher.launch(safeMarkdownFileName(document.title))
                        },
                        modifier = Modifier.testTag("document_export_button"),
                    ) {
                        Text(stringResource(R.string.document_export_action))
                    }
                    IconButton(
                        onClick = { viewModel.navigate(AppRoute.DocumentEditor(document.id)) },
                        modifier = Modifier.testTag("document_edit_button"),
                    ) {
                        Icon(
                            imageVector = Icons.Default.Edit,
                            contentDescription = stringResource(R.string.document_edit_action),
                            tint = MaterialTheme.colorScheme.onBackground,
                        )
                    }
                    IconButton(
                        onClick = { showDeleteConfirm = true },
                        modifier = Modifier.testTag("document_delete_button"),
                    ) {
                        Icon(
                            imageVector = Icons.Default.Delete,
                            contentDescription = stringResource(R.string.document_delete_action),
                            tint = MaterialTheme.colorScheme.onBackground,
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
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        } else {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .navigationBarsPadding()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 18.dp, vertical = 12.dp),
            ) {
                Text(
                    text = stringResource(R.string.document_meta, document.version),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(12.dp))
                if (document.content.isBlank()) {
                    Text(
                        text = stringResource(R.string.document_preview_empty),
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    MarkdownText(
                        markdown = document.content,
                        color = MaterialTheme.colorScheme.onBackground,
                        fontSize = 15.sp,
                    )
                }
                Spacer(Modifier.height(24.dp))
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
        if (documentId != null && document == null) {
            Box(
                modifier = Modifier.fillMaxSize(),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = stringResource(R.string.document_loading),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        } else {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .bottomBarAndImePadding()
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
                    shape = RoundedCornerShape(16.dp),
                )
                OutlinedTextField(
                    value = content,
                    onValueChange = { content = it },
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f)
                        .testTag("document_content_input"),
                    label = { Text(stringResource(R.string.document_content_label)) },
                    shape = RoundedCornerShape(16.dp),
                )
                Button(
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
                        .fillMaxWidth()
                        .testTag("document_save_button"),
                ) {
                    Text(stringResource(R.string.document_save_action))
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

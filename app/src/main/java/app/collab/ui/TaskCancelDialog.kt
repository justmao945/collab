package app.collab.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.collab.R
import app.collab.director.PendingTaskCancelRequest

/**
 * Single native confirmation dialog shown before a model-initiated task_cancel reaches the
 * Agent Node. Dismissing or declining always returns without side effects.
 */
@Composable
fun TaskCancelConfirmationDialog(
    request: PendingTaskCancelRequest,
    onConfirm: () -> Unit,
    onDecline: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDecline,
        modifier = Modifier.testTag("task_cancel_dialog"),
        title = { Text(stringResource(R.string.task_cancel_dialog_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = stringResource(R.string.task_cancel_dialog_worker, request.workerName),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Text(
                    text = stringResource(R.string.task_cancel_dialog_brief_label),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    text = request.workerBrief.ifBlank { stringResource(R.string.worker_none) },
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 6,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        },
        confirmButton = {
            TextButton(
                onClick = onConfirm,
                modifier = Modifier.testTag("task_cancel_confirm"),
            ) {
                Text(
                    text = stringResource(R.string.task_cancel_confirm),
                    color = MaterialTheme.colorScheme.error,
                )
            }
        },
        dismissButton = {
            TextButton(
                onClick = onDecline,
                modifier = Modifier.testTag("task_cancel_decline"),
            ) {
                Text(stringResource(R.string.task_cancel_decline))
            }
        },
    )
}

package app.collab.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.collab.R
import app.collab.director.PendingApprovalRequest

/** App-level confirmation dialog for `task` creation and `schedule_add`. */
@Composable
internal fun ApprovalDialog(
    request: PendingApprovalRequest,
    onApprove: () -> Unit,
    onDecline: () -> Unit,
) {
    val titleRes = if (request.isSchedule) {
        R.string.approval_dialog_schedule_title
    } else {
        R.string.approval_dialog_task_title
    }
    AlertDialog(
        onDismissRequest = onDecline,
        modifier = Modifier.testTag("approval_dialog"),
        title = { Text(stringResource(titleRes)) },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                if (request.isSchedule) {
                    DetailLine(
                        stringResource(R.string.approval_dialog_schedule_name, request.scheduleName),
                    )
                    DetailLine(
                        stringResource(
                            R.string.approval_dialog_schedule_cadence,
                            request.scheduleCadence,
                        ),
                    )
                    DetailLine(
                        stringResource(R.string.approval_dialog_schedule_prompt, request.brief),
                    )
                } else {
                    DetailLine(
                        stringResource(R.string.approval_dialog_project, request.projectId),
                    )
                    DetailLine(
                        stringResource(
                            R.string.approval_dialog_tier,
                            tierLabel(request.tier),
                            request.tier,
                        ),
                    )
                    DetailLine(
                        stringResource(R.string.approval_dialog_executor, request.executor),
                    )
                    DetailLine(
                        stringResource(R.string.approval_dialog_brief, request.brief),
                    )
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = onApprove,
                modifier = Modifier.testTag("approval_confirm"),
            ) {
                Text(
                    text = stringResource(R.string.approval_confirm),
                    color = MaterialTheme.colorScheme.primary,
                    fontWeight = FontWeight.SemiBold,
                )
            }
        },
        dismissButton = {
            TextButton(
                onClick = onDecline,
                modifier = Modifier.testTag("approval_decline"),
            ) {
                Text(stringResource(R.string.approval_decline))
            }
        },
    )
}

@Composable
private fun DetailLine(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.bodyMedium,
        fontSize = 13.sp,
        lineHeight = 19.sp,
        color = MaterialTheme.colorScheme.onSurface,
    )
}

@Composable
private fun tierLabel(tier: String): String = stringResource(
    when (tier) {
        "small" -> R.string.child_agent_tier_small
        "good" -> R.string.child_agent_tier_good
        "slow" -> R.string.child_agent_tier_slow
        else -> R.string.child_agent_tier_good
    },
)

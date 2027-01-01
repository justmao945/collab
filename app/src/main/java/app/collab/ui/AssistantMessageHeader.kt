package app.collab.ui

import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.collab.R

/** Assistant identity row: 24dp brand mark, comfortable optical gap, then the quiet sender label. */
@Composable
internal fun AssistantMessageHeader(timeText: String? = null) {
    Row(
        modifier = Modifier.testTag("assistant_header"),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        CollabMark(size = 24.dp)
        Spacer(Modifier.width(10.dp))
        Text(
            text = stringResource(R.string.agent_name),
            style = MaterialTheme.typography.labelMedium,
            fontSize = 13.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            fontWeight = FontWeight.SemiBold,
        )
        if (timeText != null) {
            Spacer(Modifier.width(4.dp))
            Text(
                text = "${stringResource(R.string.message_time_separator)} $timeText",
                style = MaterialTheme.typography.labelMedium,
                fontSize = 13.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                fontWeight = FontWeight.Normal,
            )
        }
    }
}

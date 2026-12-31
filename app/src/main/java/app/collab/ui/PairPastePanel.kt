package app.collab.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import app.collab.R

/** Paste-pairing fallback panel: same payload validation as the QR scanner, errors shown inline. */
@Composable
internal fun PastePairingPanel(
    text: String,
    invalid: Boolean,
    pairing: Boolean,
    onTextChange: (String) -> Unit,
    onSubmit: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 4.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        OutlinedTextField(
            value = text,
            onValueChange = onTextChange,
            label = { Text(stringResource(R.string.pair_paste_input_label)) },
            placeholder = { Text(stringResource(R.string.pair_paste_hint)) },
            singleLine = false,
            minLines = 2,
            maxLines = 4,
            isError = invalid,
            modifier = Modifier
                .fillMaxWidth()
                .testTag("pair_paste_input"),
        )
        if (invalid) {
            Text(
                text = stringResource(R.string.pair_paste_invalid),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.testTag("pair_paste_error"),
            )
        }
        CollabPrimaryButton(
            text = stringResource(R.string.pair_paste_submit),
            onClick = onSubmit,
            enabled = !pairing,
            modifier = Modifier
                .fillMaxWidth()
                .testTag("pair_paste_submit"),
        )
    }
}

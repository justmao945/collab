package app.collab.security

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import app.collab.R
import app.collab.ui.BannerMessage
import app.collab.ui.CollabPrimaryButton
import app.collab.ui.CollabMark

/** Full-screen lock gate shown while the optional app lock requires biometric/device auth. */
@Composable
fun AppLockScreen(
    error: String?,
    onUnlock: () -> Unit,
) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .statusBarsPadding()
            .navigationBarsPadding()
            .testTag("applock_screen"),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            modifier = Modifier
                .widthIn(max = 420.dp)
                .fillMaxWidth()
                .padding(horizontal = 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            CollabMark(size = 56.dp)
            Text(
                text = stringResource(R.string.applock_title),
                style = MaterialTheme.typography.headlineSmall,
                color = MaterialTheme.colorScheme.onBackground,
                textAlign = TextAlign.Center,
                modifier = Modifier.testTag("applock_title"),
            )
            Text(
                text = stringResource(R.string.applock_message),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
            if (!error.isNullOrBlank()) {
                BannerMessage(
                    text = error,
                    isError = true,
                    modifier = Modifier.testTag("applock_error"),
                )
            }
            CollabPrimaryButton(
                text = stringResource(R.string.applock_unlock),
                onClick = onUnlock,
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("applock_unlock_button"),
            )
        }
    }
}

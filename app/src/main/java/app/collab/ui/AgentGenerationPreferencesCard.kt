package app.collab.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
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

/**
 * Shared Generation preferences section: Chat slots editable controls, while child detail slots
 * static read-only values into the exact same section/card/header spacing.
 */
@Composable
internal fun AgentPreferencesCard(
    effortContent: @Composable ColumnScope.() -> Unit,
    thresholdContent: @Composable ColumnScope.() -> Unit,
    modifier: Modifier = Modifier,
) {
    SectionTitle(stringResource(R.string.settings_agent_preferences_section))
    QuietCard(modifier = modifier) {
        Column(
            modifier = Modifier.padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(10.dp),
                content = effortContent,
            )
            Hairline()
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(10.dp),
                content = thresholdContent,
            )
        }
    }
}

@Composable
internal fun AgentPreferenceHeader(
    title: String,
    hint: String,
    modifier: Modifier = Modifier,
    titleTag: String? = null,
    isError: Boolean = false,
) {
    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(5.dp)) {
        Text(
            text = title,
            style = MaterialTheme.typography.titleSmall,
            fontSize = 15.sp,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = if (titleTag != null) Modifier.testTag(titleTag) else Modifier,
        )
        Text(
            text = hint,
            style = MaterialTheme.typography.bodySmall,
            fontSize = 11.5.sp,
            lineHeight = 16.sp,
            color = if (isError) {
                MaterialTheme.colorScheme.error
            } else {
                MaterialTheme.colorScheme.onSurfaceVariant
            },
        )
    }
}

/** Static value chip used instead of an editable field on read-only agent detail. */
@Composable
internal fun ReadOnlyPreferenceValue(
    text: String,
    modifier: Modifier = Modifier,
    valueTag: String? = null,
) {
    Surface(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp),
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.65f),
        tonalElevation = 0.dp,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = text,
                style = MaterialTheme.typography.bodyLarge,
                fontSize = 15.sp,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = if (valueTag != null) Modifier.testTag(valueTag) else Modifier,
            )
        }
    }
}

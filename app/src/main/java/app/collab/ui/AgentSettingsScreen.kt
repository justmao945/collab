package app.collab.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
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
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.collab.AppRoute
import app.collab.CollabUiState
import app.collab.CollabViewModel
import app.collab.R
import app.collab.model.DEFAULT_AGENT_PROMPT
import app.collab.model.MAX_THRESHOLD_PERCENT
import app.collab.model.MIN_THRESHOLD_PERCENT
import app.collab.provider.ProviderCatalog
import java.text.NumberFormat

@Composable
fun AgentSettingsScreen(
    state: CollabUiState,
    viewModel: CollabViewModel,
) {
    val settings = state.agentSettings
    val model = settings.model
    val provider = ProviderCatalog.require(model.providerId)
    val providerReady = state.providerKeyPresent[provider.id] == true
    val focusManager = LocalFocusManager.current
    var effort by rememberSaveable { mutableStateOf(settings.effort) }
    var thresholdText by rememberSaveable { mutableStateOf(settings.contextThresholdPercent.toString()) }
    var saveState by remember { mutableStateOf(AgentSaveState.IDLE) }
    var retryAction by remember { mutableStateOf<(() -> Unit)?>(null) }

    LaunchedEffect(settings.effort, model.key) {
        effort = settings.effort
    }
    LaunchedEffect(settings.contextThresholdPercent) {
        if (thresholdText.trim().toIntOrNull() != settings.contextThresholdPercent) {
            thresholdText = settings.contextThresholdPercent.toString()
        }
    }

    fun persist(
        nextEffort: String = effort,
        nextThreshold: Int = thresholdText.trim().toIntOrNull()
            ?.takeIf { it in MIN_THRESHOLD_PERCENT..MAX_THRESHOLD_PERCENT }
            ?: settings.contextThresholdPercent,
    ) {
        val providerId = model.providerId
        val modelId = model.modelId
        val action: () -> Unit = {
            saveState = AgentSaveState.SAVING
            viewModel.saveAgentSettings(
                providerId = providerId,
                modelId = modelId,
                effort = nextEffort,
                thresholdPercent = nextThreshold,
            ) { result ->
                saveState = if (result.isSuccess) AgentSaveState.SAVED else AgentSaveState.ERROR
            }
        }
        retryAction = action
        action()
    }

    val parsedThreshold = thresholdText.trim().toIntOrNull()
    val thresholdValid = parsedThreshold != null &&
        parsedThreshold in MIN_THRESHOLD_PERCENT..MAX_THRESHOLD_PERCENT
    val previewThreshold = parsedThreshold
        ?.coerceIn(MIN_THRESHOLD_PERCENT, MAX_THRESHOLD_PERCENT)
        ?: settings.contextThresholdPercent
    val previewTokens = settings.copy(contextThresholdPercent = previewThreshold).thresholdTokens
    val tokenFormatter = remember { NumberFormat.getIntegerInstance() }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .testTag("settings_agent_screen"),
    ) {
        CollabBackBar(
            title = stringResource(R.string.settings_agent_title),
            onBack = { viewModel.back() },
        )
        Column(
            modifier = Modifier
                .weight(1f)
                .align(Alignment.CenterHorizontally)
                .widthIn(max = 640.dp)
                .fillMaxWidth()
                .bottomBarAndImePadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                text = stringResource(R.string.settings_agent_page_hint),
                style = MaterialTheme.typography.bodySmall,
                fontSize = 12.sp,
                lineHeight = 18.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 4.dp),
            )
            AgentAutoSaveRow(
                state = saveState,
                onRetry = { retryAction?.invoke() },
            )

            SectionTitle(stringResource(R.string.settings_agent_route_section))
            QuietCard {
                Column {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable(role = Role.Button) { viewModel.navigate(AppRoute.AgentModel) }
                            .testTag("agent_model_route")
                            .padding(start = 14.dp, end = 12.dp, top = 13.dp, bottom = 13.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(11.dp),
                    ) {
                        ProviderMark(provider = provider, size = 44.dp)
                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(3.dp),
                        ) {
                            Text(
                                text = model.name,
                                style = MaterialTheme.typography.titleSmall,
                                fontSize = 14.5.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                            Text(
                                text = provider.name + " · " + stringResource(
                                    R.string.agent_context_window,
                                    contextWindowText(model.contextWindowTokens),
                                ),
                                style = MaterialTheme.typography.bodySmall,
                                fontSize = 11.5.sp,
                                lineHeight = 16.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        CollabStatusPill(
                            text = stringResource(
                                if (providerReady) {
                                    R.string.provider_api_key_saved_state
                                } else {
                                    R.string.provider_api_key_missing_state
                                },
                            ),
                            containerColor = if (providerReady) {
                                MaterialTheme.colorScheme.primary.copy(alpha = 0.12f)
                            } else {
                                MaterialTheme.colorScheme.surfaceVariant
                            },
                            contentColor = if (providerReady) {
                                MaterialTheme.colorScheme.primary
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            },
                            modifier = Modifier.testTag("agent_key_status"),
                        )
                        Icon(
                            painter = painterResource(R.drawable.ic_chevron_right),
                            contentDescription = null,
                            tint = LocalCollabColors.current.chevron,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                    if (!providerReady) {
                        Hairline()
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .background(MaterialTheme.colorScheme.tertiary.copy(alpha = 0.07f))
                                .padding(start = 14.dp, end = 4.dp, top = 2.dp, bottom = 2.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = stringResource(R.string.agent_not_signed_in),
                                style = MaterialTheme.typography.bodySmall,
                                fontSize = 11.5.sp,
                                lineHeight = 16.sp,
                                color = MaterialTheme.colorScheme.tertiary,
                                modifier = Modifier.weight(1f),
                            )
                            TextButton(
                                onClick = { viewModel.navigate(AppRoute.ProviderDetail(provider.id)) },
                                modifier = Modifier
                                    .heightIn(min = 44.dp)
                                    .testTag("agent_model_sign_in"),
                            ) {
                                Text(
                                    text = stringResource(R.string.agent_sign_in),
                                    style = MaterialTheme.typography.labelLarge,
                                    color = MaterialTheme.colorScheme.primary,
                                    fontWeight = FontWeight.SemiBold,
                                )
                            }
                        }
                    }
                }
            }

            SectionTitle(stringResource(R.string.settings_agent_preferences_section))
            QuietCard {
                Column(
                    modifier = Modifier.padding(18.dp),
                    verticalArrangement = Arrangement.spacedBy(16.dp),
                ) {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                            Text(
                                text = stringResource(R.string.agent_effort_label),
                                style = MaterialTheme.typography.titleSmall,
                                fontSize = 15.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                            Text(
                                text = stringResource(R.string.agent_effort_hint),
                                style = MaterialTheme.typography.bodySmall,
                                fontSize = 11.5.sp,
                                lineHeight = 16.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        SegmentedChoice(
                            options = model.efforts.map { option -> option to effortLabel(option) },
                            selected = effort,
                            onSelect = { selected ->
                                if (selected != effort) {
                                    effort = selected
                                    persist(nextEffort = selected)
                                }
                            },
                            tagPrefix = "agent_effort",
                        )
                    }
                    Hairline()
                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                            Text(
                                text = stringResource(R.string.agent_threshold_title),
                                style = MaterialTheme.typography.titleSmall,
                                fontSize = 15.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.onSurface,
                                modifier = Modifier.testTag("agent_threshold_label"),
                            )
                            Text(
                                text = if (thresholdValid) {
                                    stringResource(
                                        R.string.agent_threshold_hint,
                                        previewThreshold,
                                        tokenFormatter.format(previewTokens),
                                    )
                                } else {
                                    stringResource(
                                        R.string.agent_threshold_invalid,
                                        MIN_THRESHOLD_PERCENT,
                                        MAX_THRESHOLD_PERCENT,
                                    )
                                },
                                style = MaterialTheme.typography.bodySmall,
                                fontSize = 11.5.sp,
                                lineHeight = 16.sp,
                                color = if (thresholdValid) {
                                    MaterialTheme.colorScheme.onSurfaceVariant
                                } else {
                                    MaterialTheme.colorScheme.error
                                },
                            )
                            Text(
                                text = stringResource(R.string.agent_threshold_hint_extra),
                                style = MaterialTheme.typography.bodySmall,
                                fontSize = 11.5.sp,
                                lineHeight = 16.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Surface(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 52.dp)
                                .testTag("agent_threshold_field"),
                            shape = CollabFieldShape,
                            color = MaterialTheme.colorScheme.surface,
                            border = BorderStroke(
                                1.dp,
                                if (thresholdValid) {
                                    MaterialTheme.colorScheme.outlineVariant
                                } else {
                                    MaterialTheme.colorScheme.error
                                },
                            ),
                            tonalElevation = 0.dp,
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 14.dp, vertical = 4.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                BasicTextField(
                                    value = thresholdText,
                                    onValueChange = { raw ->
                                        val filtered = raw.filter { it.isDigit() }.take(3)
                                        thresholdText = filtered
                                        val parsed = filtered.toIntOrNull()
                                        if (parsed != null &&
                                            parsed in MIN_THRESHOLD_PERCENT..MAX_THRESHOLD_PERCENT &&
                                            parsed != settings.contextThresholdPercent
                                        ) {
                                            persist(nextThreshold = parsed)
                                        }
                                    },
                                    modifier = Modifier
                                        .weight(1f)
                                        .testTag("agent_threshold_input"),
                                    singleLine = true,
                                    textStyle = TextStyle(
                                        fontSize = 16.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        textAlign = TextAlign.End,
                                        color = MaterialTheme.colorScheme.onSurface,
                                    ),
                                    cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                                    keyboardOptions = KeyboardOptions(
                                        keyboardType = KeyboardType.Number,
                                        imeAction = ImeAction.Done,
                                    ),
                                    keyboardActions = KeyboardActions(
                                        onDone = { focusManager.clearFocus() },
                                    ),
                                )
                                Text(
                                    text = "%",
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontSize = 13.sp,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }
            }

            AgentContextCard()
        }
    }
}

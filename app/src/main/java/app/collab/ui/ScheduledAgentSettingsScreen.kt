package app.collab.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.collab.AppRoute
import app.collab.CollabUiState
import app.collab.CollabViewModel
import app.collab.R
import app.collab.provider.ModelCatalog
import app.collab.provider.ProviderCatalog
import app.collab.saveScheduledAgentModel
import app.collab.schedule.MEMORY_CONSOLIDATION_SYSTEM_PROMPT
import app.collab.schedule.SCHEDULED_AGENT_SYSTEM_PROMPT
import app.collab.schedule.memoryConsolidationToolSpecs
import app.collab.schedule.scheduledAgentGeneralToolSpecs

/** Settings for the standalone background scheduled-task agent: model, effort and prompts. */
@Composable
fun ScheduledAgentSettingsScreen(
    state: CollabUiState,
    viewModel: CollabViewModel,
) {
    val scheduled = state.scheduledAgentModel
    val model = ModelCatalog.resolve(scheduled.providerId, scheduled.modelId)
    val provider = ProviderCatalog.resolve(model.providerId)
    val providerReady = state.providerKeyPresent[model.providerId] == true
    val generalTools = remember { scheduledAgentGeneralToolSpecs().map(::agentContextTool) }
    val memoryTools = remember { memoryConsolidationToolSpecs().map(::agentContextTool) }
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .testTag("scheduled_agent_screen"),
    ) {
        CollabBackBar(
            title = stringResource(R.string.scheduled_agent_title),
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
            SettingsPageHint(stringResource(R.string.scheduled_agent_page_hint))

            SectionTitle(stringResource(R.string.settings_agent_route_section))
            QuietCard {
                Column {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable(role = Role.Button) {
                                viewModel.navigate(AppRoute.ScheduledAgentModel)
                            }
                            .testTag("scheduled_agent_model_route")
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
                                text = listOf(
                                    provider.name,
                                    stringResource(
                                        R.string.agent_context_window,
                                        contextWindowText(model.contextWindowTokens),
                                    ),
                                ).joinToString(" · "),
                                style = MaterialTheme.typography.bodySmall,
                                fontSize = 11.5.sp,
                                lineHeight = 16.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        CollabStatusPill(
                            text = stringResource(
                                if (providerReady) {
                                    R.string.scheduled_agent_ready
                                } else {
                                    R.string.scheduled_agent_no_key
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
                            modifier = Modifier.testTag("scheduled_agent_key_status"),
                        )
                        Icon(
                            painter = painterResource(R.drawable.ic_chevron_right),
                            contentDescription = null,
                            tint = LocalCollabColors.current.chevron,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                    Hairline(modifier = Modifier.padding(horizontal = 14.dp))
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 14.dp, vertical = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        AgentPreferenceHeader(
                            title = stringResource(R.string.agent_effort_label),
                            hint = stringResource(R.string.agent_effort_hint),
                        )
                        SegmentedChoice(
                            options = model.efforts.map { option -> option to effortLabel(option) },
                            selected = scheduled.effort,
                            onSelect = { next ->
                                if (next != scheduled.effort) {
                                    viewModel.saveScheduledAgentModel(
                                        providerId = model.providerId,
                                        modelId = model.modelId,
                                        effort = next,
                                    )
                                }
                            },
                            tagPrefix = "scheduled_agent_effort",
                        )
                    }
                }
            }

            AgentContextCard(
                prompt = SCHEDULED_AGENT_SYSTEM_PROMPT,
                tools = generalTools,
                tagPrefix = "scheduled_agent_general",
                sectionTitleRes = R.string.scheduled_agent_general_section,
            )
            AgentContextCard(
                prompt = MEMORY_CONSOLIDATION_SYSTEM_PROMPT,
                tools = memoryTools,
                tagPrefix = "scheduled_agent_memory",
                sectionTitleRes = R.string.scheduled_agent_memory_section,
            )
        }
    }
}

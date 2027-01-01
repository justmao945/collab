package app.collab.ui

import androidx.annotation.DrawableRes
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.collab.R
import app.collab.model.ChildAgentExecutorId
import app.collab.model.ChildAgentExecutorIds
import app.collab.model.ChildAgentExecutorLabels
import app.collab.model.ChildAgentTier
import app.collab.model.ChildTierModelOverride
import app.collab.model.ChildTierModelOverrides
import app.collab.model.NodeAgentItem
import app.collab.model.agentsFor
import app.collab.model.distinctModelNames
import app.collab.model.distinctResolvedModelNames
import app.collab.model.distinctRoles
import app.collab.model.isResolvedModelName
import app.collab.provider.ModelCatalog

internal fun tierIconRes(tier: ChildAgentTier): Int = when (tier) {
    ChildAgentTier.SMALL -> R.drawable.ic_tier_small
    ChildAgentTier.GOOD -> R.drawable.ic_tier_good
    ChildAgentTier.SLOW -> R.drawable.ic_tier_slow
}

@Composable
internal fun tierAccent(tier: ChildAgentTier): Color = when (tier) {
    ChildAgentTier.SMALL -> MaterialTheme.colorScheme.tertiary
    ChildAgentTier.GOOD -> MaterialTheme.colorScheme.primary
    ChildAgentTier.SLOW -> LocalCollabColors.current.brandEnd
}

@DrawableRes
internal fun executorIconRes(executorId: ChildAgentExecutorId): Int = when (executorId) {
    ChildAgentExecutorIds.BUILTIN -> R.drawable.ic_agent
    ChildAgentExecutorIds.OMP -> R.drawable.ic_executor_omp
    else -> R.drawable.ic_executor_other
}

@Composable
internal fun executorDescription(executorId: ChildAgentExecutorId): String = when (executorId) {
    ChildAgentExecutorIds.BUILTIN -> stringResource(R.string.child_agent_group_desc_builtin)
    ChildAgentExecutorIds.OMP -> stringResource(R.string.child_agent_group_desc_omp)
    else -> stringResource(R.string.child_agent_group_desc_unknown)
}

/** Compact level-1 info: builtin models, other executors resolved models or roles/tier count. */
@Composable
private fun executorInfo(
    executorId: ChildAgentExecutorId,
    items: List<NodeAgentItem>,
    tierCount: Int,
): String = when (executorId) {
    ChildAgentExecutorIds.BUILTIN -> {
        val models = items.distinctModelNames(executorId)
        if (models.isEmpty()) {
            if (tierCount == 1) stringResource(R.string.child_agent_group_one_tier)
            else stringResource(R.string.child_agent_group_tiers, tierCount)
        } else {
            val modelText = if (models.size > 2) {
                models.take(2).joinToString(" / ") + " +${models.size - 2}"
            } else {
                models.joinToString(" / ")
            }
            if (tierCount == 1) {
                stringResource(R.string.child_agent_group_one_tier_models, modelText)
            } else {
                stringResource(R.string.child_agent_group_tiers_models, tierCount, modelText)
            }
        }
    }
    else -> {
        val models = items.distinctResolvedModelNames(executorId)
        val roles = items.distinctRoles(executorId)
        when {
            models.isNotEmpty() -> {
                val modelText = models.joinToString(" / ")
                if (tierCount == 1) {
                    stringResource(R.string.child_agent_group_one_tier_models, modelText)
                } else {
                    stringResource(R.string.child_agent_group_tiers_models, tierCount, modelText)
                }
            }
            roles.isNotEmpty() -> {
                val roleText = roles.joinToString(" / ")
                if (tierCount == 1) {
                    stringResource(R.string.child_agent_group_one_tier_roles, roleText)
                } else {
                    stringResource(R.string.child_agent_group_tiers_roles, tierCount, roleText)
                }
            }
            tierCount == 1 -> stringResource(R.string.child_agent_group_one_tier)
            else -> stringResource(R.string.child_agent_group_tiers, tierCount)
        }
    }
}

/**
 * One full-width level-1 agent card: identical style for every executor (same icon container and
 * title-row pill placement); only the executor glyph differs. The enabled executor shows a primary
 * border and an in-use pill; every other card shows its configured status instead.
 */
@Composable
internal fun ChildAgentGroupCard(
    executorId: ChildAgentExecutorId,
    items: List<NodeAgentItem>,
    inUse: Boolean,
    onOpenGroup: (ChildAgentExecutorId, String) -> Unit,
) {
    val tiers = ChildAgentTier.ordered.filter { tier -> items.agentsFor(tier, executorId).isNotEmpty() }
    val info = executorInfo(executorId, items, tiers.size)
    val configured = items.any { it.configured }
    val nodes = items.map { it.nodeId to it.nodeName.ifBlank { it.nodeId } }.distinctBy { it.first }
    val firstNodeId = nodes.firstOrNull()?.first
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    val accent = MaterialTheme.colorScheme.primary
    QuietCard(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("child_agent_group_$executorId"),
        border = if (inUse) BorderStroke(1.5.dp, accent) else null,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .then(
                    if (firstNodeId != null) {
                        Modifier.clickable(role = Role.Button) { onOpenGroup(executorId, firstNodeId) }
                    } else {
                        Modifier
                    },
                )
                .padding(horizontal = 16.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(40.dp)
                        .clip(RoundedCornerShape(13.dp))
                        .background(MaterialTheme.colorScheme.surfaceVariant),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        painter = painterResource(executorIconRes(executorId)),
                        contentDescription = null,
                        tint = muted,
                        modifier = Modifier.size(22.dp),
                    )
                }
                Row(
                    modifier = Modifier.weight(1f),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = ChildAgentExecutorLabels.title(executorId),
                        style = MaterialTheme.typography.titleSmall,
                        fontSize = 15.5.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.weight(1f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (inUse) {
                        CollabStatusPill(
                            text = stringResource(R.string.child_agent_group_in_use),
                            modifier = Modifier.testTag("child_agent_group_in_use_list"),
                            containerColor = MaterialTheme.colorScheme.primaryContainer,
                            contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                            leadingDot = true,
                        )
                    } else {
                        CollabStatusPill(
                            text = stringResource(
                                if (configured) R.string.child_agent_configured
                                else R.string.child_agent_unconfigured,
                            ),
                            modifier = Modifier.testTag("child_agent_group_status_$executorId"),
                            containerColor = (if (configured) accent else muted).copy(alpha = 0.13f),
                            contentColor = if (configured) accent else muted,
                            leadingDot = true,
                        )
                    }
                }
            }
            Text(
                text = executorDescription(executorId),
                style = MaterialTheme.typography.bodySmall,
                fontSize = 12.sp,
                lineHeight = 17.sp,
                color = muted,
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("child_agent_group_desc_$executorId"),
                maxLines = 3,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = info,
                style = MaterialTheme.typography.bodyMedium,
                fontSize = 13.sp,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("child_agent_group_info_$executorId"),
            )
            if (nodes.size > 1) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    for ((nodeId, nodeName) in nodes) {
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(10.dp))
                                .clickable(role = Role.Button) { onOpenGroup(executorId, nodeId) }
                                .testTag("child_agent_group_node_${executorId}_$nodeId")
                                .padding(vertical = 4.dp),
                        ) {
                            NodeBadge(label = nodeName)
                        }
                    }
                }
            }
        }
    }
}

/** One full-width level-2 tier card: read-only config chips; tapping opens the detail. */
@Composable
internal fun ChildAgentGroupTierCard(
    tier: ChildAgentTier,
    executorId: ChildAgentExecutorId,
    item: NodeAgentItem?,
    onOpenDetail: (NodeAgentItem) -> Unit,
    override: ChildTierModelOverride? = null,
) {
    val accent = tierAccent(tier)
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    QuietCard(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .then(
                    if (item != null) {
                        Modifier.clickable(role = Role.Button) { onOpenDetail(item) }
                    } else {
                        Modifier
                    },
                )
                .testTag("child_agent_group_tier_${tier.id}")
                .padding(horizontal = 16.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                TierIcon(tier = tier, enabled = item != null, size = 40.dp)
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            text = tier.label(),
                            style = MaterialTheme.typography.titleSmall,
                            fontSize = 15.5.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = if (item != null) MaterialTheme.colorScheme.onSurface else muted,
                        )
                        Text(
                            text = tier.subtitle(),
                            style = MaterialTheme.typography.labelMedium,
                            fontSize = 11.5.sp,
                            fontWeight = FontWeight.Medium,
                            color = if (item != null) accent else muted,
                        )
                    }
                }
            }
            val chips = if (item == null) {
                listOf(TierConfigChip(stringResource(R.string.child_agent_tier_unavailable_here)))
            } else {
                childAgentConfigChips(item, executorId, override)
            }
            TierSummaryChips(tierId = tier.id, chips = chips)
        }
    }
}

internal data class TierConfigChip(
    val text: String,
    val flexible: Boolean = false,
)

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun TierSummaryChips(
    tierId: String,
    chips: List<TierConfigChip>,
) {
    if (chips.isEmpty()) return
    FlowRow(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("child_agent_group_tier_summary_$tierId"),
        verticalArrangement = Arrangement.spacedBy(6.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        chips.forEachIndexed { index, chip ->
            Text(
                text = chip.text,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = if (chip.flexible) 1 else Int.MAX_VALUE,
                softWrap = !chip.flexible,
                overflow = if (chip.flexible) TextOverflow.Ellipsis else TextOverflow.Clip,
                modifier = Modifier
                    .then(if (chip.flexible) Modifier.weight(1f, fill = false) else Modifier)
                    .testTag("child_agent_group_tier_chip_${tierId}_$index")
                    .clip(RoundedCornerShape(999.dp))
                    .background(MaterialTheme.colorScheme.surfaceVariant)
                    .padding(horizontal = 6.dp, vertical = 3.dp),
            )
        }
    }
}

@Composable
internal fun childAgentConfigChips(
    item: NodeAgentItem,
    executor: ChildAgentExecutorId,
    override: ChildTierModelOverride? = null,
): List<TierConfigChip> {
    if (!item.configured) return listOf(TierConfigChip(stringResource(R.string.child_agent_unconfigured)))
    val model = item.modelName.ifBlank { item.modelAlias }.trim()
    return when (executor) {
        ChildAgentExecutorIds.BUILTIN -> {
            val activeOverride = ChildTierModelOverrides.validOverride(override)
            val overrideModel = ChildTierModelOverrides.modelSpec(activeOverride)
            val effectiveModel = overrideModel?.name ?: model
            val effectiveEffort = activeOverride?.effort ?: item.effort
            val modelChip = TierConfigChip(
                effectiveModel.ifEmpty { stringResource(R.string.worker_none) },
                flexible = true,
            )
            val effortChip = effectiveEffort.takeIf { it.isNotBlank() }
                ?.let { effortLabel(it) }
                ?.let { TierConfigChip(stringResource(R.string.child_agent_summary_effort, it)) }
            val contextTokens = overrideModel?.contextWindowTokens
                ?: ModelCatalog.find(item.provider, item.modelId)?.contextWindowTokens
            val contextChip = contextTokens
                ?.let { contextWindowText(it) }
                ?.let { TierConfigChip(stringResource(R.string.child_agent_summary_context, it)) }
            listOfNotNull(modelChip, effortChip, contextChip)
        }
        else -> {
            val effort = item.effort.takeIf { it.isNotBlank() }?.let { effortLabel(it) }
            val effortChip = effort?.let {
                TierConfigChip(stringResource(R.string.child_agent_summary_effort, it))
            }
            val role = item.role.trim()
            val roleChip = role.takeIf { it.isNotEmpty() }
                ?.let { TierConfigChip(stringResource(R.string.child_agent_role_summary, it)) }
            val modelName = item.modelName.trim()
            val modelChip = modelName.takeIf(::isResolvedModelName)
                ?.let { TierConfigChip(it, flexible = true) }
            listOfNotNull(roleChip, modelChip, effortChip)
        }
    }
}

package app.collab.ui

import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.collab.AppRoute
import app.collab.CollabUiState
import app.collab.CollabViewModel
import app.collab.FunctionItem
import app.collab.R
import app.collab.StreamPacing
import app.collab.TimelineFollow
import app.collab.TimelineItem
import app.collab.UiLogic
import app.collab.model.ContextUsage
import app.collab.data.ChatStore
import app.collab.director.DirectorPhase
import app.collab.model.WorkerDisplay
import app.collab.model.WorkerSummary
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.isActive


@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun ComposerBar(
    state: CollabUiState,
    functionsOpen: Boolean,
    contextDetailsOpen: Boolean,
    onDraftChange: (String) -> Unit,
    onOpenFunctions: () -> Unit,
    onToggleContextDetails: () -> Unit,
    onSend: () -> Unit,
    onHeightChanged: (Int) -> Unit,
) {
    val canSend = UiLogic.canSend(state.draft)
    val functionsDescription = stringResource(R.string.composer_functions_description)
    val taskProgress = rememberTaskProgress(state)
    val taskProgressStateDescription = taskProgressDescription(taskProgress)
    val sendDescription = stringResource(R.string.composer_send_description)
    val contextDetailsDescription = stringResource(R.string.composer_context_details_description)
    val usage = ContextUsage.display(
        usedTokens = state.lastPromptTokens,
        triggerTokens = state.agentSettings.thresholdTokens,
    )
    val showRing = ContextUsage.showRing(state.lastPromptTokens, state.directorActive)
    val indeterminate = ContextUsage.indeterminate(state.lastPromptTokens, state.directorActive)
    val usageDescription = usage?.let {
        stringResource(
            R.string.composer_context_usage_description,
            it.percent,
            it.usedTokens,
            it.limitTokens,
        )
    }
    val actionDescription = listOfNotNull(sendDescription, usageDescription, contextDetailsDescription)
        .joinToString(", ")
    val placeholderText = stringResource(R.string.composer_placeholder)
    // Craft's composer pill sits over the timeline; a translucent surface keeps text scrolling
    // underneath readable while the input and controls stay legible in both themes.
    val surfaceAlpha = if (isSystemInDarkTheme()) 0.80f else 0.78f
    var focused by remember { mutableStateOf(false) }
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("composer_bar")
            .onSizeChanged { onHeightChanged(it.height) }
            .padding(start = 12.dp, end = 12.dp, top = 4.dp, bottom = 12.dp),
        contentAlignment = Alignment.Center,
    ) {
        Surface(
            modifier = Modifier
                .widthIn(max = 720.dp)
                .fillMaxWidth()
                .heightIn(min = 52.dp),
            shape = RoundedCornerShape(26.dp),
            color = MaterialTheme.colorScheme.surface.copy(alpha = surfaceAlpha),
            contentColor = MaterialTheme.colorScheme.onSurface,
            tonalElevation = 0.dp,
            shadowElevation = 8.dp,
            border = BorderStroke(
                width = 1.5.dp,
                color = if (focused) {
                    MaterialTheme.colorScheme.primary.copy(alpha = 0.55f)
                } else {
                    LocalCollabColors.current.cardBorder
                },
            ),
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 4.dp, vertical = 2.dp),
                verticalAlignment = Alignment.Bottom,
            ) {
                Box(
                    modifier = Modifier
                        .size(48.dp)
                        .testTag("composer_functions_button")
                        .semantics {
                            contentDescription = functionsDescription
                            stateDescription = taskProgressStateDescription
                            role = Role.Button
                        }
                        .clip(CircleShape)
                        .clickable(role = Role.Button, onClick = onOpenFunctions),
                    contentAlignment = Alignment.Center,
                ) {
                    TaskProgressRing(
                        progress = taskProgress,
                        modifier = Modifier
                            .size(46.dp)
                            .testTag("composer_task_progress"),
                    )
                    Box(
                        modifier = Modifier
                            .size(38.dp)
                            .clip(CircleShape)
                            .background(
                                if (functionsOpen) {
                                    MaterialTheme.colorScheme.primaryContainer
                                } else {
                                    MaterialTheme.colorScheme.surfaceVariant
                                },
                            ),
                        contentAlignment = Alignment.Center,
                    ) {
                        AppsGlyph(
                            size = 20.dp,
                            color = if (functionsOpen) {
                                MaterialTheme.colorScheme.onPrimaryContainer
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            },
                        )
                    }
                }
                BasicTextField(
                    value = state.draft,
                    onValueChange = onDraftChange,
                    modifier = Modifier
                        .weight(1f)
                        .onFocusChanged { focused = it.isFocused }
                        .semantics { contentDescription = placeholderText }
                        .testTag("composer_input"),
                    textStyle = TextStyle(
                        fontSize = 16.sp,
                        lineHeight = 22.sp,
                        color = MaterialTheme.colorScheme.onSurface,
                    ),
                    cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                    maxLines = 5,
                    keyboardOptions = KeyboardOptions(
                        imeAction = if (canSend) ImeAction.Send else ImeAction.Default,
                    ),
                    keyboardActions = KeyboardActions(
                        onSend = { if (canSend) onSend() },
                    ),
                    decorationBox = { innerTextField ->
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 4.dp, vertical = 13.dp),
                            contentAlignment = Alignment.CenterStart,
                        ) {
                            if (state.draft.isEmpty()) {
                                Text(
                                    text = placeholderText,
                                    fontSize = 16.sp,
                                    lineHeight = 22.sp,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.74f),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            innerTextField()
                        }
                    },
                )
                Box(
                    modifier = Modifier
                        .size(48.dp)
                        .testTag("composer_action_button")
                        .semantics {
                            contentDescription = actionDescription
                            role = Role.Button
                        }
                        .clip(CircleShape)
                        .combinedClickable(
                            enabled = true,
                            onClickLabel = sendDescription,
                            role = Role.Button,
                            onLongClickLabel = contextDetailsDescription,
                            onLongClick = onToggleContextDetails,
                            onClick = {
                                if (canSend) {
                                    onSend()
                                } else if (contextDetailsOpen) {
                                    onToggleContextDetails()
                                }
                            },
                        ),
                    contentAlignment = Alignment.Center,
                ) {
                    if (showRing) {
                        ProgressRing(
                            progress = usage?.percent,
                            indeterminate = indeterminate,
                            active = state.directorActive && !indeterminate,
                            modifier = Modifier
                                .size(46.dp)
                                .testTag("composer_context_ring"),
                            strokeWidth = 2.dp,
                        )
                    }
                    Box(
                        modifier = Modifier
                            .size(38.dp)
                            .clip(CircleShape)
                            .background(
                                if (canSend) {
                                    MaterialTheme.colorScheme.primary
                                } else {
                                    MaterialTheme.colorScheme.surfaceVariant
                                },
                            ),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.Send,
                            contentDescription = null,
                            tint = if (canSend) {
                                MaterialTheme.colorScheme.onPrimary
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.55f)
                            },
                            modifier = Modifier.size(19.dp),
                        )
                    }
                }
            }
        }
    }
}

@Composable
internal fun FunctionPanel(
    runningTasks: Int,
    onSelect: (FunctionItem) -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier.testTag("function_sheet"),
        shape = RoundedCornerShape(20.dp),
        color = MaterialTheme.colorScheme.surface,
        contentColor = MaterialTheme.colorScheme.onSurface,
        border = BorderStroke(1.dp, LocalCollabColors.current.cardBorder),
        tonalElevation = 0.dp,
        shadowElevation = 12.dp,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 8.dp, vertical = 8.dp)
                .testTag("function_sheet_grid"),
            verticalAlignment = Alignment.Top,
        ) {
            for (item in UiLogic.functionItems) {
                FunctionGridItem(
                    item = item,
                    badgeCount = if (item == FunctionItem.TASKS) runningTasks else 0,
                    onClick = { onSelect(item) },
                    modifier = Modifier.weight(1f),
                )
            }
            repeat(4 - UiLogic.functionItems.size) {
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = 82.dp)
                        .testTag("function_sheet_spacer"),
                )
            }
        }
    }
}

@Composable
private fun FunctionGridItem(
    item: FunctionItem,
    badgeCount: Int,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val label = stringResource(
        when (item) {
            FunctionItem.TASKS -> R.string.function_tasks
            FunctionItem.SETTINGS -> R.string.function_settings
        },
    )
    val tag = when (item) {
        FunctionItem.TASKS -> "function_item_tasks"
        FunctionItem.SETTINGS -> "function_item_settings"
    }
    val palette = LocalCollabColors.current
    Column(
        modifier = modifier
            .heightIn(min = 82.dp)
            .clip(RoundedCornerShape(18.dp))
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 2.dp, vertical = 6.dp)
            .testTag(tag),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Top,
    ) {
        Box(contentAlignment = Alignment.TopEnd) {
            CraftFunctionIcon(item = item, size = 48.dp)
            if (badgeCount > 0) {
                val badgeDescription = stringResource(R.string.function_badge_description, badgeCount)
                Box(
                    modifier = Modifier
                        .offset(x = 7.dp, y = (-5).dp)
                        .defaultMinSize(minWidth = 18.dp, minHeight = 18.dp)
                        .clip(CircleShape)
                        .background(palette.badge)
                        .semantics { contentDescription = badgeDescription }
                        .padding(horizontal = 5.dp, vertical = 1.dp)
                        .testTag("function_badge_tasks"),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = badgeCount.toString(),
                        style = MaterialTheme.typography.labelSmall,
                        fontSize = 10.sp,
                        lineHeight = 13.sp,
                        fontWeight = FontWeight.Bold,
                        color = palette.onBadge,
                    )
                }
            }
        }
        Spacer(Modifier.height(8.dp))
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall,
            fontSize = 12.5.sp,
            lineHeight = 16.sp,
            fontWeight = FontWeight.Medium,
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.Center,
        )
    }
}

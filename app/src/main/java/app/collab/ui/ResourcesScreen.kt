package app.collab.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.collab.CollabUiState
import app.collab.CollabViewModel
import app.collab.R
import app.collab.model.RESOURCE_KIND_PDF
import app.collab.model.RESOURCE_KIND_TEXT
import app.collab.model.RESOURCE_KIND_WEB
import app.collab.model.ResourceItem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope

internal const val RESOURCE_FILTER_ALL = "all"
internal const val RESOURCE_FILTER_IMAGES = "images"
internal const val RESOURCE_FILTER_WEB = "web"
internal const val RESOURCE_FILTER_DOCS = "docs"

internal fun matchesResourceFilter(item: ResourceItem, filter: String): Boolean = when (filter) {
    RESOURCE_FILTER_IMAGES -> item.isImage
    RESOURCE_FILTER_WEB -> item.kind == RESOURCE_KIND_WEB || item.mime.equals("image/svg+xml", true)
    RESOURCE_FILTER_DOCS -> item.kind in listOf(RESOURCE_KIND_PDF, RESOURCE_KIND_TEXT) ||
        (item.kind != "image" && item.kind != RESOURCE_KIND_WEB && item.kind != "video")
    else -> true
}

@Composable
fun ResourcesScreen(
    state: CollabUiState,
    viewModel: CollabViewModel,
    workerId: String? = null,
    nodeId: String? = null,
) {
    var filter by rememberSaveable { mutableStateOf(RESOURCE_FILTER_ALL) }
    var projectFilter by rememberSaveable { mutableStateOf<String?>(null) }
    var projectMenuOpen by remember { mutableStateOf(false) }
    var resources by remember(workerId, nodeId) { mutableStateOf<List<ResourceItem>>(emptyList()) }
    var loading by remember(workerId, nodeId) { mutableStateOf(true) }
    var loadFailed by remember(workerId, nodeId) { mutableStateOf(false) }
    var reloadKey by remember { mutableIntStateOf(0) }
    var actionItem by remember { mutableStateOf<ResourceItem?>(null) }
    val nodeIdsKey = state.pairedNodes.map { it.nodeId }.sorted().joinToString(",")

    LaunchedEffect(workerId, nodeId, reloadKey, nodeIdsKey) {
        val repo = viewModel.container.resourceRepository
        if (repo == null) {
            loading = false
            return@LaunchedEffect
        }
        loading = true
        loadFailed = false
        val nodeIds = nodeId?.let { listOf(it) } ?: state.pairedNodes.map { it.nodeId }
        val results = coroutineScope {
            nodeIds.map { nid ->
                async(Dispatchers.IO) {
                    runCatching { repo.list(nid, workerId = workerId) }.getOrNull()
                }
            }.map { it.await() }
        }
        val loaded = results.filterNotNull().flatten().sortedByDescending { it.modifiedAt }
        resources = loaded.distinctBy { "${it.nodeId}:${it.id}" }
        loadFailed = loaded.isEmpty() && results.any { it == null } && nodeIds.isNotEmpty()
        loading = false
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .testTag("resources_screen"),
    ) {
        CollabBackBar(
            title = stringResource(R.string.resources_title),
            onBack = { viewModel.back() },
            actions = {
                IconButton(
                    onClick = { reloadKey++ },
                    modifier = Modifier.size(48.dp).testTag("resources_refresh"),
                ) {
                    Icon(
                        imageVector = Icons.Default.Refresh,
                        contentDescription = stringResource(R.string.workers_refresh_description),
                        tint = MaterialTheme.colorScheme.onBackground,
                    )
                }
            },
        )
        LazyColumn(
            modifier = Modifier
                .weight(1f)
                .widthIn(max = 760.dp)
                .align(Alignment.CenterHorizontally)
                .fillMaxWidth()
                .testTag("resources_list"),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            item(key = "filters") {
                Row(
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    val filters = listOf(
                        RESOURCE_FILTER_ALL to R.string.resource_filter_all,
                        RESOURCE_FILTER_IMAGES to R.string.resource_filter_images,
                        RESOURCE_FILTER_WEB to R.string.resource_filter_web,
                        RESOURCE_FILTER_DOCS to R.string.resource_filter_docs,
                    )
                    filters.forEach { (key, labelRes) ->
                        ResourceFilterPill(
                            label = stringResource(labelRes),
                            selected = filter == key,
                            onClick = { filter = key },
                            tag = "resource_filter_$key",
                        )
                    }
                }
            }
            val projectIds = resources.map { it.projectId }.distinct()
            if (projectIds.size > 1) {
                item(key = "project_filter") {
                    Box {
                        Surface(
                            color = MaterialTheme.colorScheme.surface,
                            shape = RoundedCornerShape(10.dp),
                            modifier = Modifier
                                .clickable { projectMenuOpen = true }
                                .testTag("resource_project_filter"),
                        ) {
                            Text(
                                text = projectFilter ?: stringResource(R.string.resource_filter_all),
                                fontSize = 12.sp,
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
                            )
                        }
                        DropdownMenu(
                            expanded = projectMenuOpen,
                            onDismissRequest = { projectMenuOpen = false },
                            containerColor = MaterialTheme.colorScheme.surface,
                        ) {
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.resource_filter_all)) },
                                onClick = { projectFilter = null; projectMenuOpen = false },
                            )
                            projectIds.forEach { pid ->
                                DropdownMenuItem(
                                    text = { Text(pid) },
                                    onClick = { projectFilter = pid; projectMenuOpen = false },
                                )
                            }
                        }
                    }
                }
            }
            val filtered = resources.filter { matchesResourceFilter(it, filter) }
                .filter { projectFilter == null || it.projectId == projectFilter }
            item(key = "count") {
                Text(
                    text = if (workerId != null) {
                        val title = resources.firstOrNull()?.workerTitle.orEmpty()
                        if (title.isBlank()) stringResource(R.string.resources_count, filtered.size)
                        else stringResource(R.string.resources_task_filter, title)
                    } else {
                        stringResource(R.string.resources_count, filtered.size)
                    },
                    fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            when {
                loading -> item(key = "loading") {
                    Box(modifier = Modifier.fillMaxWidth().padding(32.dp), contentAlignment = Alignment.Center) {
                        CircularProgressIndicator(modifier = Modifier.size(24.dp), strokeWidth = 2.dp)
                    }
                }
                loadFailed -> item(key = "error") {
                    BannerMessage(
                        text = stringResource(R.string.resources_load_error) + " · " + stringResource(R.string.resource_retry),
                        isError = true,
                        modifier = Modifier
                            .clickable { reloadKey++ }
                            .testTag("resources_error_retry"),
                    )
                }
                filtered.isEmpty() -> item(key = "empty") {
                    QuietCard {
                        Column(modifier = Modifier.padding(20.dp)) {
                            Text(
                                text = stringResource(R.string.resources_empty),
                                fontSize = 14.sp,
                                fontWeight = FontWeight.SemiBold,
                                modifier = Modifier.testTag("resources_empty"),
                            )
                            Spacer(Modifier.height(8.dp))
                            Text(
                                text = stringResource(R.string.resources_empty_hint),
                                fontSize = 12.5.sp,
                                lineHeight = 19.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
                filter == RESOURCE_FILTER_IMAGES -> {
                    val images = filtered.filter { it.isImage }
                    val nonImages = filtered.filter { !it.isImage }
                    val rows = images.chunked(3)
                    items(count = rows.size, key = { idx -> "img_row_$idx" }) { idx ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            rows[idx].forEach { res ->
                                ImageResourceTile(
                                    item = res,
                                    viewModel = viewModel,
                                    onClick = {
                                        if (!openInlineResource(res, viewModel, images)) actionItem = res
                                    },
                                    modifier = Modifier.weight(1f),
                                )
                            }
                            repeat(3 - rows[idx].size) { Spacer(Modifier.weight(1f)) }
                        }
                    }
                    items(nonImages, key = { "other_${it.id}" }) { res ->
                        Surface(
                            color = MaterialTheme.colorScheme.surface,
                            shape = RoundedCornerShape(16.dp),
                            border = androidx.compose.foundation.BorderStroke(1.dp, LocalCollabColors.current.cardBorder),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            ResourceCompactRow(
                                item = res,
                                viewModel = viewModel,
                                onClick = {
                                    if (!openInlineResource(res, viewModel, emptyList())) actionItem = res
                                },
                            )
                        }
                    }
                }
                else -> {
                    item(key = "list_card") {
                        Surface(
                            color = MaterialTheme.colorScheme.surface,
                            shape = RoundedCornerShape(16.dp),
                            border = androidx.compose.foundation.BorderStroke(1.dp, LocalCollabColors.current.cardBorder),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Column {
                                filtered.forEachIndexed { index, res ->
                                    ResourceCompactRow(
                                        item = res,
                                        viewModel = viewModel,
                                        onClick = {
                                            if (!openInlineResource(res, viewModel, filtered.filter { it.isImage })) {
                                                actionItem = res
                                            }
                                        },
                                    )
                                    if (index != filtered.lastIndex) {
                                        Hairline(Modifier.padding(start = 66.dp, end = 14.dp))
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
    actionItem?.let { res ->
        ResourceFileActionDialog(item = res, viewModel = viewModel, onDismiss = { actionItem = null })
    }
}

@Composable
internal fun ResourceFilterPill(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    tag: String,
    modifier: Modifier = Modifier,
) {
    Box(
        modifier = modifier
            .heightIn(min = 36.dp)
            .clip(RoundedCornerShape(18.dp))
            .background(if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surface)
            .border(
                1.dp,
                if (selected) MaterialTheme.colorScheme.primary else LocalCollabColors.current.cardBorder,
                RoundedCornerShape(18.dp),
            )
            .clickable(onClick = onClick)
            .testTag(tag)
            .padding(horizontal = 14.dp, vertical = 7.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            fontSize = 12.5.sp,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
            color = if (selected) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurface,
        )
    }
}

@Composable
private fun ImageResourceTile(
    item: ResourceItem,
    viewModel: CollabViewModel,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(12.dp))
            .clickable(onClick = onClick)
            .testTag("resource_tile_${item.id}"),
    ) {
        ResourceThumbnail(
            item = item,
            viewModel = viewModel,
            modifier = Modifier
                .fillMaxWidth()
                .height(112.dp)
                .clip(RoundedCornerShape(12.dp)),
        )
        Spacer(Modifier.height(4.dp))
        Text(
            text = item.name.ifBlank { item.relPath },
            fontSize = 11.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

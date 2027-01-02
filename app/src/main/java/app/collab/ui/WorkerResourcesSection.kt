package app.collab.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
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
import app.collab.CollabViewModel
import app.collab.R
import app.collab.model.ResourceItem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
fun WorkerResourcesSection(
    workerId: String,
    nodeId: String?,
    viewModel: CollabViewModel,
    resourceCountHint: Int = 0,
) {
    val resolvedNodeId = nodeId ?: viewModel.uiState.value.workerNodeId(workerId) ?: return
    val repo = viewModel.container.resourceRepository ?: return
    var resources by remember(workerId, resolvedNodeId) { mutableStateOf<List<ResourceItem>>(emptyList()) }
    var loaded by remember(workerId, resolvedNodeId) { mutableStateOf(false) }
    var reloadKey by remember { mutableIntStateOf(0) }
    var actionItem by remember { mutableStateOf<ResourceItem?>(null) }

    LaunchedEffect(workerId, resolvedNodeId, reloadKey, resourceCountHint) {
        resources = withContext(Dispatchers.IO) {
            runCatching { repo.list(resolvedNodeId, workerId = workerId) }.getOrDefault(emptyList())
        }
        loaded = true
    }

    if (!loaded || resources.isEmpty()) {
        actionItem?.let { res ->
            ResourceFileActionDialog(item = res, viewModel = viewModel, onDismiss = { actionItem = null })
        }
        return
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("worker_resources_section"),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        QuietCard {
            Column(modifier = Modifier.padding(vertical = 12.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = stringResource(R.string.resources_section_title),
                        style = MaterialTheme.typography.titleSmall,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.weight(1f),
                    )
                    Text(
                        text = stringResource(R.string.resources_view_all, resources.size),
                        fontSize = 12.5.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier
                            .clickable {
                                viewModel.navigate(app.collab.Resources(workerId = workerId, nodeId = resolvedNodeId))
                            }
                            .padding(vertical = 4.dp)
                            .testTag("worker_resources_view_all"),
                    )
                }
                Spacer(Modifier.height(10.dp))
                val images = resources.filter { it.isImage }
                val nonImages = resources.filter { !it.isImage }
                if (images.isNotEmpty()) {
                    LazyRow(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        items(images.take(20), key = { it.id }) { res ->
                            Column(
                                modifier = Modifier
                                    .width(104.dp)
                                    .clickable {
                                        if (!openInlineResource(res, viewModel, images)) actionItem = res
                                    }
                                    .testTag("worker_resource_thumb_${res.id}"),
                            ) {
                                ResourceThumbnail(
                                    item = res,
                                    viewModel = viewModel,
                                    modifier = Modifier
                                        .size(104.dp)
                                        .clip(RoundedCornerShape(12.dp)),
                                )
                                Spacer(Modifier.height(4.dp))
                                Text(
                                    text = res.name,
                                    fontSize = 11.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                    if (nonImages.isNotEmpty()) Spacer(Modifier.height(8.dp))
                }
                nonImages.take(4).forEach { res ->
                    ResourceCompactRow(
                        item = res,
                        viewModel = viewModel,
                        onClick = {
                            if (!openInlineResource(res, viewModel, images)) actionItem = res
                        },
                    )
                }
            }
        }
        actionItem?.let { res ->
            ResourceFileActionDialog(item = res, viewModel = viewModel, onDismiss = { actionItem = null })
        }
    }
}

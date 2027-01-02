package app.collab.ui

import android.graphics.BitmapFactory
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import android.util.LruCache
import androidx.compose.foundation.layout.height
import app.collab.CollabViewModel
import app.collab.R
import app.collab.ResourceImageViewer
import app.collab.ResourceTextPreview
import app.collab.ResourceWebPreview
import app.collab.model.RESOURCE_KIND_PDF
import app.collab.model.RESOURCE_KIND_TEXT
import app.collab.model.RESOURCE_KIND_VIDEO
import app.collab.model.RESOURCE_KIND_WEB
import app.collab.model.ResourceItem
import app.collab.model.formatResourceBytes
import app.collab.resource.ResourceFileExporter
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

fun isInlinePreviewable(item: ResourceItem): Boolean =
    (item.isImage && !item.mime.equals("image/svg+xml", ignoreCase = true)) ||
        item.isWeb ||
        item.kind == RESOURCE_KIND_TEXT

fun isWebViewPreviewable(item: ResourceItem): Boolean =
    item.isWeb || item.mime.equals("image/svg+xml", ignoreCase = true)

/** Holds sibling images for in-session swipe paging in the fullscreen viewer (never persisted). */
object ResourcePreviewSession {
    var images: List<ResourceItem> = emptyList()
}

fun openInlineResource(
    item: ResourceItem,
    viewModel: CollabViewModel,
    imageSiblings: List<ResourceItem> = emptyList(),
): Boolean {
    return when {
        item.isImage && !item.mime.equals("image/svg+xml", ignoreCase = true) -> {
            ResourcePreviewSession.images = imageSiblings.ifEmpty { listOf(item) }
            viewModel.navigate(ResourceImageViewer(item))
            true
        }
        isWebViewPreviewable(item) -> {
            viewModel.navigate(ResourceWebPreview(item))
            true
        }
        item.kind == RESOURCE_KIND_TEXT -> {
            viewModel.navigate(ResourceTextPreview(item))
            true
        }
        else -> false
    }
}

internal object ResourceThumbnailCache {
    private val cache = object : LruCache<String, ImageBitmap>(32 * 1024 * 1024) {
        override fun sizeOf(key: String, value: ImageBitmap): Int = value.width * value.height * 4
    }

    fun get(id: String): ImageBitmap? = cache.get(id)
    fun put(id: String, bitmap: ImageBitmap) {
        if (bitmap.width * bitmap.height * 4 <= 32 * 1024 * 1024) cache.put(id, bitmap)
    }
}

@Composable
fun ResourceThumbnail(
    item: ResourceItem,
    viewModel: CollabViewModel,
    modifier: Modifier = Modifier,
    maxDim: Int = 320,
) {
    var bitmap by remember(item.id) { mutableStateOf(ResourceThumbnailCache.get(item.id)) }
    LaunchedEffect(item.id) {
        val cached = ResourceThumbnailCache.get(item.id)
        if (cached != null) {
            bitmap = cached
            return@LaunchedEffect
        }
        val repo = viewModel.container.resourceRepository ?: return@LaunchedEffect
        val decoded = withContext(Dispatchers.IO) {
            runCatching {
                val file: File = repo.localFile(item)
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeFile(file.absolutePath, bounds)
                if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return@runCatching null
                var sample = 1
                while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= maxDim) sample *= 2
                val opts = BitmapFactory.Options().apply { inSampleSize = sample }
                BitmapFactory.decodeFile(file.absolutePath, opts)?.asImageBitmap()
            }.getOrNull()
        }
        if (decoded != null) {
            ResourceThumbnailCache.put(item.id, decoded)
            bitmap = decoded
        }
    }
    val current = bitmap
    if (current != null) {
        Image(
            bitmap = current,
            contentDescription = item.name,
            contentScale = ContentScale.Crop,
            modifier = modifier.background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f)),
        )
    } else {
        Box(
            modifier = modifier.background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f)),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                painter = painterResource(R.drawable.ic_image),
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary.copy(alpha = 0.8f),
                modifier = Modifier.size(28.dp),
            )
        }
    }
}

fun resourceTypeIconRes(item: ResourceItem): Int = when (item.kind) {
    RESOURCE_KIND_WEB -> R.drawable.ic_web
    RESOURCE_KIND_VIDEO -> R.drawable.ic_executor_omp
    RESOURCE_KIND_PDF, RESOURCE_KIND_TEXT -> R.drawable.ic_models
    else -> R.drawable.ic_resource_folder
}

@Composable
fun ResourceCompactRow(
    item: ResourceItem,
    viewModel: CollabViewModel,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = 60.dp)
            .testTag("resource_row_${item.id}")
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(11.dp),
    ) {
        if (item.isImage) {
            ResourceThumbnail(
                item = item,
                viewModel = viewModel,
                modifier = Modifier.size(44.dp).clip(RoundedCornerShape(10.dp)),
            )
        } else {
            Box(
                modifier = Modifier
                    .size(44.dp)
                    .clip(RoundedCornerShape(11.dp))
                    .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.12f)),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    painter = painterResource(resourceTypeIconRes(item)),
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(22.dp),
                )
            }
        }
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = item.name.ifBlank { item.relPath },
                style = MaterialTheme.typography.titleSmall,
                fontSize = 13.5.sp,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.height(2.dp))
            val subtitle = buildString {
                append(formatResourceBytes(item.sizeBytes))
                if (item.workerTitle.isNotBlank()) append(" · ").append(item.workerTitle)
            }
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                fontSize = 11.5.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Icon(
            painter = painterResource(R.drawable.ic_chevron_right),
            contentDescription = null,
            tint = LocalCollabColors.current.chevron,
            modifier = Modifier.size(18.dp),
        )
    }
}

@Composable
fun ResourceFileActionDialog(
    item: ResourceItem,
    viewModel: CollabViewModel,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var feedback by remember { mutableStateOf<String?>(null) }
    val savedGalleryMsg = stringResource(R.string.resource_saved_gallery)
    val savedDownloadsMsg = stringResource(R.string.resource_saved_downloads)
    val saveFailedMsg = stringResource(R.string.resource_save_failed)
    val openFailedMsg = stringResource(R.string.resource_open_failed)

    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = { Text(text = item.name.ifBlank { item.relPath }, maxLines = 2, overflow = TextOverflow.Ellipsis) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    text = "${formatResourceBytes(item.sizeBytes)} · ${item.workerTitle}",
                    fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                val runAction: (suspend (android.content.Context, File) -> String?) -> Unit = { action ->
                    if (!busy) {
                        scope.launch {
                            busy = true
                            feedback = null
                            try {
                                val repo = viewModel.container.resourceRepository
                                if (repo == null) {
                                    feedback = saveFailedMsg
                                } else {
                                    val file = withContext(Dispatchers.IO) { repo.localFile(item) }
                                    feedback = action(context, file)
                                }
                            } catch (_: Exception) {
                                feedback = saveFailedMsg
                            } finally {
                                busy = false
                            }
                        }
                    }
                }
                TextButton(
                    enabled = !busy,
                    onClick = { runAction { ctx, file -> if (ResourceFileExporter.openWithSystem(ctx, file, item.mime)) null else openFailedMsg } },
                    modifier = Modifier.testTag("resource_action_open_system"),
                ) { Text(stringResource(R.string.resource_open_system)) }
                TextButton(
                    enabled = !busy,
                    onClick = { runAction { ctx, file -> if (ResourceFileExporter.saveToDownloads(ctx, file, item.name, item.mime)) savedDownloadsMsg else saveFailedMsg } },
                    modifier = Modifier.testTag("resource_action_save_downloads"),
                ) { Text(stringResource(R.string.resource_save_downloads)) }
                TextButton(
                    enabled = !busy,
                    onClick = { runAction { ctx, file -> ResourceFileExporter.shareFile(ctx, file, item.mime); null } },
                    modifier = Modifier.testTag("resource_action_share"),
                ) { Text(stringResource(R.string.resource_share)) }
                if (item.isImage) {
                    TextButton(
                        enabled = !busy,
                        onClick = { runAction { ctx, file -> if (ResourceFileExporter.saveToGallery(ctx, file, item.name, item.mime)) savedGalleryMsg else saveFailedMsg } },
                        modifier = Modifier.testTag("resource_action_save_gallery"),
                    ) { Text(stringResource(R.string.resource_save_gallery)) }
                }
                if (busy) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                        Text(stringResource(R.string.resource_loading), fontSize = 12.sp)
                    }
                }
                feedback?.let { msg ->
                    Text(
                        text = msg,
                        fontSize = 12.sp,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.testTag("resource_action_feedback"),
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss, enabled = !busy) { Text(stringResource(R.string.action_cancel)) }
        },
    )
}

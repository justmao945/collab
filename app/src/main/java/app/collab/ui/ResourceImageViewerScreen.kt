package app.collab.ui

import android.graphics.BitmapFactory
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.collab.CollabViewModel
import app.collab.R
import app.collab.model.ResourceItem
import app.collab.resource.ResourceFileExporter
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun ResourceImageViewerScreen(
    initialItem: ResourceItem,
    viewModel: CollabViewModel,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val siblings = remember(initialItem.id) {
        val fromSession = ResourcePreviewSession.images.filter { it.isImage && !it.mime.equals("image/svg+xml", true) }
        if (fromSession.any { it.id == initialItem.id }) fromSession else listOf(initialItem)
    }
    val initialIndex = siblings.indexOfFirst { it.id == initialItem.id }.coerceAtLeast(0)
    val pagerState = rememberPagerState(initialPage = initialIndex, pageCount = { siblings.size })
    var feedback by remember { mutableStateOf<String?>(null) }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xFF090B10))
            .testTag("resource_image_viewer"),
    ) {
        HorizontalPager(
            state = pagerState,
            modifier = Modifier.fillMaxSize(),
        ) { page ->
            ImageViewerPage(item = siblings[page], viewModel = viewModel)
        }

        Row(
            modifier = Modifier
                .align(Alignment.TopCenter)
                .fillMaxWidth()
                .background(Color(0xB3090B10))
                .padding(horizontal = 8.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(
                onClick = { viewModel.back() },
                modifier = Modifier.size(44.dp).testTag("resource_viewer_close"),
            ) {
                Icon(
                    imageVector = Icons.Default.Close,
                    contentDescription = null,
                    tint = Color.White,
                )
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = siblings.getOrNull(pagerState.currentPage)?.name ?: initialItem.name,
                    color = Color.White,
                    fontSize = 14.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (siblings.size > 1) {
                    Text(
                        text = "${pagerState.currentPage + 1} / ${siblings.size}",
                        color = Color(0xB3FFFFFF),
                        fontSize = 11.sp,
                    )
                }
            }
            val current = siblings.getOrNull(pagerState.currentPage) ?: initialItem
            IconButton(
                onClick = {
                    scope.launch {
                        feedback = runCatching {
                            val file = withContext(Dispatchers.IO) {
                                viewModel.container.resourceRepository?.localFile(current)
                            }
                            if (file != null && ResourceFileExporter.saveToGallery(context, file, current.name, current.mime)) {
                                context.getString(R.string.resource_saved_gallery)
                            } else context.getString(R.string.resource_save_failed)
                        }.getOrDefault(context.getString(R.string.resource_save_failed))
                    }
                },
                modifier = Modifier.size(44.dp).testTag("resource_image_save_gallery"),
            ) {
                Icon(
                    painter = painterResource(R.drawable.ic_download),
                    contentDescription = stringResource(R.string.resource_save_gallery),
                    tint = Color.White,
                )
            }
            TextButton(
                onClick = {
                    scope.launch {
                        runCatching {
                            val file = withContext(Dispatchers.IO) {
                                viewModel.container.resourceRepository?.localFile(current)
                            }
                            if (file != null) ResourceFileExporter.shareFile(context, file, current.mime)
                            else feedback = context.getString(R.string.resource_save_failed)
                        }.onFailure { feedback = context.getString(R.string.resource_save_failed) }
                    }
                },
                modifier = Modifier.testTag("resource_image_share"),
            ) { Text(stringResource(R.string.resource_share), color = Color.White, fontSize = 13.sp) }
        }

        feedback?.let { msg ->
            Column(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .navigationBarsPadding()
                    .padding(16.dp),
            ) {
                BannerMessage(text = msg, isError = msg == context.getString(R.string.resource_save_failed))
            }
        }
    }
}

@Composable
private fun ImageViewerPage(item: ResourceItem, viewModel: CollabViewModel) {
    var bitmap by remember(item.id) { mutableStateOf<ImageBitmap?>(null) }
    var failed by remember(item.id) { mutableStateOf(false) }
    var scale by remember(item.id) { mutableFloatStateOf(1f) }
    var offset by remember(item.id) { mutableStateOf(Offset.Zero) }

    LaunchedEffect(item.id) {
        val decoded = withContext(Dispatchers.IO) {
            runCatching {
                val file: File = viewModel.container.resourceRepository?.localFile(item) ?: return@runCatching null
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeFile(file.absolutePath, bounds)
                var sample = 1
                while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= 4096) sample *= 2
                BitmapFactory.decodeFile(file.absolutePath, BitmapFactory.Options().apply { inSampleSize = sample })
                    ?.asImageBitmap()
            }.getOrNull()
        }
        if (decoded != null) bitmap = decoded else failed = true
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .testTag("resource_image_page_${item.id}"),
        contentAlignment = Alignment.Center,
    ) {
        val current = bitmap
        when {
            current != null -> Image(
                bitmap = current,
                contentDescription = item.name,
                contentScale = ContentScale.Fit,
                modifier = Modifier
                    .fillMaxSize()
                    .padding(top = 56.dp, bottom = 24.dp)
                    .pointerInput(item.id) {
                        detectTapGestures(
                            onDoubleTap = {
                                if (scale > 1.01f) {
                                    scale = 1f
                                    offset = Offset.Zero
                                } else {
                                    scale = 2f
                                }
                            },
                        )
                    }
                    .then(
                        if (scale > 1.01f) {
                            Modifier.pointerInput(item.id, scale) {
                                detectTransformGestures { _, pan, zoom, _ ->
                                    val next = (scale * zoom).coerceIn(1f, 6f)
                                    scale = next
                                    offset = if (next <= 1.01f) Offset.Zero else offset + pan
                                }
                            }
                        } else {
                            Modifier
                        },
                    )
                    .graphicsLayer {
                        scaleX = scale
                        scaleY = scale
                        translationX = offset.x
                        translationY = offset.y
                    },
            )
            failed -> Text(
                text = stringResource(R.string.resources_load_error),
                color = Color(0xCCFFFFFF),
                fontSize = 13.sp,
            )
            else -> CircularProgressIndicator(
                modifier = Modifier.size(28.dp),
                strokeWidth = 2.dp,
                color = Color.White,
            )
        }
    }
}

package app.collab.ui

import android.graphics.BitmapFactory
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.draw.drawBehind
import app.collab.model.WallpaperIds
import app.collab.storage.WallpaperImageMath
import app.collab.storage.WallpaperImageStore
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Chat/background renderer for the six Craft presets and the app-private custom image copy. */
@Composable
internal fun WallpaperBackdrop(
    wallpaperId: String,
    customAvailable: Boolean,
    modifier: Modifier = Modifier,
    applyImageScrim: Boolean = true,
) {
    val id = if (wallpaperId == WallpaperIds.CUSTOM && !customAvailable) WallpaperIds.DEFAULT else wallpaperId
    if (id == WallpaperIds.DEFAULT) return
    if (id == WallpaperIds.CUSTOM) {
        val context = androidx.compose.ui.platform.LocalContext.current
        val file = remember(context) { File(context.filesDir, WallpaperImageStore.IMAGE_FILE) }
        val bitmap = rememberWallpaperBitmap(file)
        Box(modifier = modifier) {
            if (bitmap != null) {
                Image(
                    bitmap = bitmap,
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                )
            }
            if (applyImageScrim) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(
                            if (isSystemInDarkTheme()) {
                                Color.Black.copy(alpha = 0.34f)
                            } else {
                                Color.White.copy(alpha = 0.24f)
                            },
                        ),
                )
            }
        }
        return
    }
    val dark = isSystemInDarkTheme()
    val brushModifier = Modifier.drawBehind { drawWallpaperPreset(id, dark) }
    Box(modifier = modifier.then(brushModifier))
}

@Composable
private fun rememberWallpaperBitmap(file: File): ImageBitmap? {
    val key = if (file.isFile && file.length() > 0L) {
        "${file.path}:${file.length()}:${file.lastModified()}"
    } else {
        null
    }
    var bitmap by remember(key) { mutableStateOf(WallpaperBitmapCache.peek(key)) }
    LaunchedEffect(key) {
        bitmap = WallpaperBitmapCache.load(key, file)
    }
    return bitmap
}

private fun DrawScope.drawWallpaperPreset(id: String, dark: Boolean) {
    val colors: List<Color>
    val start: Offset
    val end: Offset
    when (id) {
        WallpaperIds.MIST -> {
            colors = if (dark) listOf(
                Color(0xFF141B2B), Color(0xFF211B30), Color(0xFF12231E),
            ) else listOf(
                Color(0xFFEDF4FF), Color(0xFFF8F4FF), Color(0xFFEDF8F4),
            )
            start = Offset(size.width * 0.82f, 0f)
            end = Offset(size.width * 0.18f, size.height)
        }
        WallpaperIds.SUNSET -> {
            colors = if (dark) listOf(
                Color(0xFF2B191C), Color(0xFF241A2C), Color(0xFF171C2D),
            ) else listOf(
                Color(0xFFFFF0E6), Color(0xFFF8EDF8), Color(0xFFEDF0FF),
            )
            start = Offset(size.width * 0.82f, 0f)
            end = Offset(size.width * 0.18f, size.height)
        }
        WallpaperIds.FOREST -> {
            colors = if (dark) listOf(
                Color(0xFF12231C), Color(0xFF20251A), Color(0xFF132126),
            ) else listOf(
                Color(0xFFEAF6EE), Color(0xFFF4F6E8), Color(0xFFE8F2F5),
            )
            start = Offset(size.width * 0.82f, 0f)
            end = Offset(size.width * 0.18f, size.height)
        }
        WallpaperIds.AURORA -> {
            colors = if (dark) listOf(
                Color(0xFF101C33), Color(0xFF211A3C), Color(0xFF391C32), Color(0xFF102C27),
            ) else listOf(
                Color(0xFFD9F2FF), Color(0xFFE8DCFF), Color(0xFFFFD9E8), Color(0xFFD8F5E6),
            )
            start = Offset(size.width, size.height * 0.08f)
            end = Offset(0f, size.height * 0.92f)
        }
        WallpaperIds.DRIFT -> {
            val baseColors = if (dark) {
                listOf(Color(0xFF121521), Color(0xFF101D1B))
            } else {
                listOf(Color(0xFFF5F7FF), Color(0xFFEEF8F3))
            }
            drawRect(
                Brush.linearGradient(
                    colors = baseColors,
                    start = Offset(size.width * 0.78f, 0f),
                    end = Offset(size.width * 0.22f, size.height),
                ),
            )
            val first = if (dark) Color(65, 112, 189).copy(alpha = 0.38f) else Color(117, 189, 255).copy(alpha = 0.55f)
            val second = if (dark) Color(172, 72, 112).copy(alpha = 0.30f) else Color(255, 168, 196).copy(alpha = 0.40f)
            drawRect(
                Brush.radialGradient(
                    colors = listOf(first, Color.Transparent),
                    center = Offset(size.width * 0.18f, size.height * 0.24f),
                    radius = size.maxDimension * 0.55f,
                ),
            )
            drawRect(
                Brush.radialGradient(
                    colors = listOf(second, Color.Transparent),
                    center = Offset(size.width * 0.82f, size.height * 0.70f),
                    radius = size.maxDimension * 0.60f,
                ),
            )
            return
        }
        else -> return
    }
    drawRect(Brush.linearGradient(colors = colors, start = start, end = end))
}

private object WallpaperBitmapCache {
    private val mutex = Mutex()
    private var cachedKey: String? = null
    private var cached: ImageBitmap? = null

    fun peek(key: String?): ImageBitmap? = synchronized(this) {
        if (key != null && key == cachedKey) cached else null
    }

    suspend fun load(key: String?, file: File): ImageBitmap? {
        if (key == null) return null
        return mutex.withLock {
            synchronized(this) {
                if (cachedKey == key) return cached
            }
            val decoded = withContext(Dispatchers.IO) { decodeScaled(file) }
            synchronized(this) {
                cachedKey = key
                cached = decoded
            }
            decoded
        }
    }

    private fun decodeScaled(file: File): ImageBitmap? = runCatching {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.path, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return@runCatching null
        val options = BitmapFactory.Options().apply {
            inSampleSize = WallpaperImageMath.sampleSize(bounds.outWidth, bounds.outHeight, 1600)
        }
        BitmapFactory.decodeFile(file.path, options)?.asImageBitmap()
    }.getOrNull()
}

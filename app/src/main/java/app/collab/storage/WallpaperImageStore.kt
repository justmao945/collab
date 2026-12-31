package app.collab.storage

import android.content.ContentResolver
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.net.Uri
import androidx.exifinterface.media.ExifInterface
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Decodes one picked image, normalizes EXIF, and atomically replaces filesDir/wallpaper.jpg. */
class WallpaperImageStore(
    private val context: Context,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    val imageFile: File get() = File(context.filesDir, IMAGE_FILE)

    fun hasImage(): Boolean = imageFile.isFile && imageFile.length() > 0L

    suspend fun saveSelected(uri: Uri): Result<Unit> = withContext(ioDispatcher) {
        try {
            saveSelectedBlocking(uri)
            Result.success(Unit)
        } catch (e: Throwable) {
            wallpaperImportFailure(e)?.let { return@withContext it } ?: throw e
        }
    }

    private fun saveSelectedBlocking(uri: Uri) {
        val resolver = context.contentResolver
        val orientation = readOrientation(resolver, uri)
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        open(resolver, uri).use { BitmapFactory.decodeStream(it, null, bounds) }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
            throw IOException("Selected file is not an image")
        }
        val options = BitmapFactory.Options().apply {
            inSampleSize = WallpaperImageMath.sampleSize(bounds.outWidth, bounds.outHeight)
        }
        val decoded = open(resolver, uri).use { BitmapFactory.decodeStream(it, null, options) }
            ?: throw IOException("Could not decode selected image")
        var transformed: Bitmap? = null
        try {
            transformed = orientAndScale(decoded, orientation)
            writeJpeg(transformed)
        } finally {
            if (transformed != null && transformed != decoded) transformed.recycle()
            decoded.recycle()
        }
    }

    private fun open(resolver: ContentResolver, uri: Uri) =
        resolver.openInputStream(uri) ?: throw IOException("Could not open selected image")

    private fun readOrientation(resolver: ContentResolver, uri: Uri): Int = try {
        open(resolver, uri).use { input ->
            ExifInterface(input).getAttributeInt(
                ExifInterface.TAG_ORIENTATION,
                ExifInterface.ORIENTATION_NORMAL,
            )
        }
    } catch (_: Exception) {
        ExifInterface.ORIENTATION_NORMAL
    }

    private fun orientAndScale(source: Bitmap, orientation: Int): Bitmap {
        val width = source.width
        val height = source.height
        val matrix = Matrix()
        when (orientation) {
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.setScale(-1f, 1f)
            ExifInterface.ORIENTATION_ROTATE_180 -> matrix.setRotate(180f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> {
                matrix.setRotate(180f)
                matrix.postScale(-1f, 1f)
            }
            ExifInterface.ORIENTATION_TRANSPOSE -> {
                matrix.setRotate(90f)
                matrix.postScale(-1f, 1f)
            }
            ExifInterface.ORIENTATION_ROTATE_90 -> matrix.setRotate(90f)
            ExifInterface.ORIENTATION_TRANSVERSE -> {
                matrix.setRotate(-90f)
                matrix.postScale(-1f, 1f)
            }
            ExifInterface.ORIENTATION_ROTATE_270 -> matrix.setRotate(-90f)
        }
        val longest = maxOf(width, height)
        if (longest > WallpaperImageMath.MAX_EDGE) {
            val scale = WallpaperImageMath.MAX_EDGE / longest.toFloat()
            matrix.postScale(scale, scale)
        }
        var result = if (matrix.isIdentity) {
            source
        } else {
            Bitmap.createBitmap(source, 0, 0, width, height, matrix, true)
        }
        try {
            val resultLongest = maxOf(result.width, result.height)
            if (resultLongest > WallpaperImageMath.MAX_EDGE) {
                val (scaledWidth, scaledHeight) = WallpaperImageMath.scaledDimensions(
                    result.width,
                    result.height,
                )
                val scaled = Bitmap.createScaledBitmap(result, scaledWidth, scaledHeight, true)
                if (scaled != result) {
                    if (result != source) result.recycle()
                    result = scaled
                }
            }
            return result
        } catch (e: Throwable) {
            if (result != source) result.recycle()
            throw e
        }
    }

    private fun writeJpeg(bitmap: Bitmap) {
        val target = File(context.filesDir, IMAGE_FILE)
        val temp = File(context.filesDir, TEMP_FILE)
        if (temp.exists() && !temp.delete()) {
            throw IOException("Could not replace temporary wallpaper")
        }
        try {
            FileOutputStream(temp).use { output ->
                if (!bitmap.compress(Bitmap.CompressFormat.JPEG, WallpaperImageMath.JPEG_QUALITY, output)) {
                    throw IOException("Could not encode wallpaper")
                }
                output.flush()
                output.fd.sync()
            }
            WallpaperFiles.atomicReplace(temp, target)
        } finally {
            if (temp.exists()) temp.delete()
        }
    }

    companion object {
        const val IMAGE_FILE = "wallpaper.jpg"
        const val TEMP_FILE = "wallpaper.jpg.tmp"
    }
}

/** Converts bounded wallpaper import failures without swallowing cancellation. */
internal fun wallpaperImportFailure(error: Throwable): Result<Unit>? = when (error) {
    is kotlinx.coroutines.CancellationException -> throw error
    is OutOfMemoryError -> Result.failure(
        IOException("Image is too large to process.", error),
    )
    is Exception -> Result.failure(error)
    else -> null
}

package app.collab.resource

import android.content.ActivityNotFoundException
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.core.content.FileProvider
import java.io.File

/** Exports cached deliverables through MediaStore or FileProvider without storage permissions. */
object ResourceFileExporter {
    private const val AUTHORITY_SUFFIX = ".fileprovider"
    private const val GALLERY_DIR = "Pictures/Collab"
    private const val DOWNLOAD_DIR = "Download/Collab"

    fun saveToGallery(context: Context, file: File, displayName: String, mime: String): Boolean = runCatching {
        val safeName = sanitizedFileName(displayName, "image")
        val resolver = context.contentResolver
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, safeName)
                put(MediaStore.Images.Media.MIME_TYPE, mime.ifBlank { "image/png" })
                put(MediaStore.Images.Media.RELATIVE_PATH, GALLERY_DIR)
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }
            val uri = resolver.insert(MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), values)
                ?: return false
            runCatching {
                resolver.openOutputStream(uri)?.use { out -> file.inputStream().use { it.copyTo(out) } }
                    ?: error("Cannot open gallery output stream")
                values.clear()
                values.put(MediaStore.Images.Media.IS_PENDING, 0)
                resolver.update(uri, values, null, null)
                true
            }.getOrElse {
                resolver.delete(uri, null, null)
                false
            }
        } else {
            legacyExternalWrite(context, file, safeName, Environment.DIRECTORY_PICTURES)
        }
    }.getOrDefault(false)

    fun saveToDownloads(context: Context, file: File, displayName: String, mime: String): Boolean = runCatching {
        val safeName = sanitizedFileName(displayName, "file")
        val resolver = context.contentResolver
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, safeName)
                put(MediaStore.Downloads.MIME_TYPE, mime.ifBlank { "application/octet-stream" })
                put(MediaStore.Downloads.RELATIVE_PATH, DOWNLOAD_DIR)
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val uri = resolver.insert(MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), values)
                ?: return false
            runCatching {
                resolver.openOutputStream(uri)?.use { out -> file.inputStream().use { it.copyTo(out) } }
                    ?: error("Cannot open download output stream")
                values.clear()
                values.put(MediaStore.Downloads.IS_PENDING, 0)
                resolver.update(uri, values, null, null)
                true
            }.getOrElse {
                resolver.delete(uri, null, null)
                false
            }
        } else {
            legacyExternalWrite(context, file, safeName, Environment.DIRECTORY_DOWNLOADS)
        }
    }.getOrDefault(false)

    fun shareFile(context: Context, file: File, mime: String) {
        val uri = contentUri(context, file)
        val send = Intent(Intent.ACTION_SEND).apply {
            type = mime.ifBlank { "application/octet-stream" }
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startActivity(Intent.createChooser(send, null))
    }

    fun openWithSystem(context: Context, file: File, mime: String): Boolean {
        val uri = contentUri(context, file)
        val view = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, mime.ifBlank { "*/*" })
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        return try {
            context.startActivity(view)
            true
        } catch (_: ActivityNotFoundException) {
            runCatching { shareFile(context, file, mime); true }.getOrDefault(false)
        }
    }

    private fun contentUri(context: Context, file: File): Uri =
        FileProvider.getUriForFile(context, context.packageName + AUTHORITY_SUFFIX, file)

    private fun sanitizedFileName(name: String, fallback: String): String {
        val cleaned = name.substringAfterLast('/').replace(Regex("[^A-Za-z0-9._\\-一-龥]"), "_").take(120)
        return cleaned.ifBlank { "$fallback-${System.currentTimeMillis()}" }
    }

    private fun legacyExternalWrite(context: Context, source: File, name: String, directory: String): Boolean {
        val parent = File(context.getExternalFilesDir(directory) ?: context.filesDir, "Collab")
        if (!parent.exists() && !parent.mkdirs()) return false
        val target = File(parent, name)
        source.inputStream().use { input -> target.outputStream().use { output -> input.copyTo(output) } }
        return target.isFile
    }
}

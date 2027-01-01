package app.collab

import android.content.ContentValues
import android.graphics.Bitmap
import android.os.Environment
import android.os.SystemClock
import android.provider.MediaStore
import android.view.View
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.io.FileOutputStream

/** Shared screenshot + layout helpers for the v2 redesign verification tests. */
object RedesignScreens {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()

    fun capture(name: String) {
        instrumentation.waitForIdleSync()
        SystemClock.sleep(400)
        val bitmap = instrumentation.uiAutomation.takeScreenshot()
        val context = instrumentation.targetContext
        val dirs = listOfNotNull(
            context.getExternalFilesDir(null)?.let { File(it, "screenshots-v2") },
            context.getExternalMediaDirs().firstOrNull()?.let { File(it, "files/screenshots/screenshots-v2") },
        ).ifEmpty { listOf(File(context.filesDir, "screenshots-v2")) }
        for (dir in dirs) {
            dir.mkdirs()
            FileOutputStream(File(dir, "$name.png")).use { out ->
                bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
            }
        }
        // The connected test task uninstalls the app afterwards, which deletes app-external dirs.
        // Also publish to shared Pictures/collab-screenshots-v2 so files survive for pulling into
        // app/build/screenshots-v2.
        runCatching { saveToSharedPictures(context, bitmap, name) }
    }

    private fun saveToSharedPictures(
        context: android.content.Context,
        bitmap: Bitmap,
        name: String,
    ) {
        val resolver = context.contentResolver
        val collection = MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        val relative = Environment.DIRECTORY_PICTURES + "/collab-screenshots-v2/"
        val fileName = "$name.png"
        resolver.delete(
            collection,
            "${MediaStore.MediaColumns.RELATIVE_PATH}=? AND ${MediaStore.MediaColumns.DISPLAY_NAME}=?",
            arrayOf(relative, fileName),
        )
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
            put(MediaStore.MediaColumns.MIME_TYPE, "image/png")
            put(MediaStore.MediaColumns.RELATIVE_PATH, relative)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = resolver.insert(collection, values) ?: return
        resolver.openOutputStream(uri)?.use { out ->
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
        }
        values.clear()
        values.put(MediaStore.MediaColumns.IS_PENDING, 0)
        resolver.update(uri, values, null, null)
    }

    fun imeBottomPx(root: View): Int {
        val insets = ViewCompat.getRootWindowInsets(root) ?: return 0
        return insets.getInsets(WindowInsetsCompat.Type.ime()).bottom
    }

    fun navigationBarBottomPx(root: View): Int {
        val insets = ViewCompat.getRootWindowInsets(root) ?: return 0
        return insets.getInsets(WindowInsetsCompat.Type.navigationBars()).bottom
    }

    fun statusBarTopPx(root: View): Int {
        val insets = ViewCompat.getRootWindowInsets(root) ?: return 0
        return insets.getInsets(WindowInsetsCompat.Type.statusBars()).top
    }
}

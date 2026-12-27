package app.collab

import android.net.Uri
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/** Wallpaper selection/import state actions split from the ViewModel. */
class WallpaperController(
    private val container: AppContainer,
    private val scope: CoroutineScope,
    private val update: ((CollabUiState) -> CollabUiState) -> Unit,
    private val setMessage: (UiText) -> Unit,
) {
    fun select(id: String) {
        scope.launch {
            val error = container.selectWallpaper(id).exceptionOrNull()
            if (error != null) report(error)
        }
    }

    fun import(uri: Uri) {
        scope.launch {
            update { it.copy(wallpaperImporting = true) }
            val result = container.importCustomWallpaper(uri)
            update {
                it.copy(
                    wallpaperImporting = false,
                    customWallpaperAvailable = container.hasCustomWallpaper(),
                )
            }
            result.exceptionOrNull()?.let(::report)
        }
    }

    fun notifyPickerError() = setMessage(UiText(R.string.wallpaper_picker_unavailable))

    private fun report(error: Throwable) {
        setMessage(UiText(R.string.wallpaper_import_failed, listOf(error.message?.take(200).orEmpty())))
    }
}

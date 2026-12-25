package app.collab

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import app.collab.data.CollabRepository
import app.collab.data.CollabStateController
import app.collab.data.EncryptedCollabRepository
import app.collab.web.CollabWebController
import kotlinx.coroutines.flow.StateFlow

class CollabViewModel @JvmOverloads constructor(
    application: Application,
    savedStateHandle: SavedStateHandle,
    repository: CollabRepository = EncryptedCollabRepository.create(application),
    clock: () -> Long = { System.currentTimeMillis() },
) : AndroidViewModel(application) {
    private val controller = CollabStateController(
        repository = repository,
        savedStateHandle = savedStateHandle,
        scope = viewModelScope,
        clock = clock,
    )

    val uiState: StateFlow<CollabUiState> = controller.uiState

    // Retained by the ViewModel so configuration changes (such as rotation) reuse the same
    // WebView without reloading. Uses applicationContext to avoid retaining an Activity.
    // Destroyed only when the ViewModel is cleared.
    val webController: CollabWebController = CollabWebController(
        context = application.applicationContext,
        onPageTitle = { entryId, title ->
            val current = uiState.value
            if (current.currentEntryId == entryId && current.entries.any { it.id == entryId }) {
                updatePageTitle(title)
            }
        },
    )

    fun showScanner() = controller.showScanner()

    fun showList() = controller.showList()

    fun onScanned(raw: String) = controller.onScanned(raw)

    fun openEntry(id: String) = controller.openEntry(id)

    fun renameEntry(id: String, name: String) = controller.renameEntry(id, name)

    fun deleteEntry(id: String) = controller.deleteEntry(id)

    fun updatePageTitle(title: String) = controller.updatePageTitle(title)

    fun consumeMessage() = controller.consumeMessage()

    override fun onCleared() {
        webController.destroy()
        super.onCleared()
    }
}

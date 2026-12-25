package app.omp.collab

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import app.omp.collab.data.CollabRepository
import app.omp.collab.data.CollabStateController
import app.omp.collab.data.EncryptedCollabRepository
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

    fun showScanner() = controller.showScanner()

    fun showList() = controller.showList()

    fun onScanned(raw: String) = controller.onScanned(raw)

    fun openEntry(id: String) = controller.openEntry(id)

    fun renameEntry(id: String, name: String) = controller.renameEntry(id, name)

    fun deleteEntry(id: String) = controller.deleteEntry(id)

    fun updatePageTitle(title: String) = controller.updatePageTitle(title)

    fun consumeMessage() = controller.consumeMessage()
}

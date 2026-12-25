package app.omp.collab.data

import androidx.lifecycle.SavedStateHandle
import app.omp.collab.AppScreen
import app.omp.collab.CollabEntry
import app.omp.collab.CollabUiState
import app.omp.collab.model.CollabDeepLink
import app.omp.collab.model.CollabEntryOrder
import app.omp.collab.model.CollabPageTitle
import app.omp.collab.storage.CollabStorageException
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * All state transitions and persistence live here so they can be exercised on the JVM with a
 * fake [CollabRepository]. [app.omp.collab.CollabViewModel] is a thin Android ViewModel wrapper.
 *
 * Every state mutation runs under [mutex], including repository writes. That serializes
 * read-modify-write cycles (scan, rename, delete, page title) so concurrent operations cannot
 * overwrite each other with a stale entry list.
 */
internal class CollabStateController(
    private val repository: CollabRepository,
    private val savedStateHandle: SavedStateHandle,
    private val scope: CoroutineScope,
    private val clock: () -> Long = { System.currentTimeMillis() },
) {
    private val mutex = Mutex()
    private val _uiState: MutableStateFlow<CollabUiState>
    val uiState: StateFlow<CollabUiState>

    init {
        val savedScreen = savedStateHandle.get<String>(KEY_SCREEN)
        val savedEntryId = savedStateHandle.get<String>(KEY_CURRENT_ENTRY_ID)
        // SCANNER is intentionally not restored across process death.
        val restoreWeb = savedScreen == AppScreen.WEB.name && !savedEntryId.isNullOrBlank()
        val initial = CollabUiState(
            screen = if (restoreWeb) AppScreen.WEB else AppScreen.LIST,
            currentEntryId = if (restoreWeb) savedEntryId else null,
            loading = true,
        )
        _uiState = MutableStateFlow(initial)
        uiState = _uiState.asStateFlow()
        persistNavigation(initial.screen, initial.currentEntryId)
        scope.launch {
            mutex.withLock {
                loadInitialEntries()
            }
        }
    }

    fun showScanner() = enqueue {
        _uiState.update {
            it.copy(
                screen = AppScreen.SCANNER,
                currentEntryId = null,
                message = null,
            )
        }
        persistNavigation(AppScreen.SCANNER, null)
    }

    fun showList() = enqueue {
        _uiState.update {
            it.copy(
                screen = AppScreen.LIST,
                currentEntryId = null,
                message = null,
            )
        }
        persistNavigation(AppScreen.LIST, null)
    }

    fun onScanned(raw: String) = enqueue {
        if (!CollabDeepLink.isValid(raw)) {
            _uiState.update {
                it.copy(
                    screen = AppScreen.SCANNER,
                    currentEntryId = null,
                    message = INVALID_LINK_MESSAGE,
                )
            }
            persistNavigation(AppScreen.SCANNER, null)
            return@enqueue
        }

        val state = _uiState.value
        val now = clock()
        val existing = state.entries.firstOrNull { it.url == raw }
        val entry: CollabEntry
        val updatedEntries: List<CollabEntry>
        if (existing != null) {
            entry = existing.copy(lastOpenedAt = now, lastSeenAt = now)
            updatedEntries = state.entries.map { if (it.id == existing.id) entry else it }
        } else {
            entry = CollabEntry(
                id = UUID.randomUUID().toString(),
                url = raw,
                createdAt = now,
                lastOpenedAt = now,
                lastSeenAt = now,
            )
            updatedEntries = state.entries + entry
        }
        val sortedEntries = updatedEntries.sortedWith(CollabEntryOrder)
        if (!persistOrReport(sortedEntries)) {
            _uiState.update {
                it.copy(
                    screen = AppScreen.SCANNER,
                    currentEntryId = null,
                )
            }
            persistNavigation(AppScreen.SCANNER, null)
            return@enqueue
        }

        _uiState.update {
            it.copy(
                entries = sortedEntries,
                screen = AppScreen.WEB,
                currentEntryId = entry.id,
                message = null,
                storageError = null,
            )
        }
        persistNavigation(AppScreen.WEB, entry.id)
    }

    fun openEntry(id: String) = enqueue {
        val state = _uiState.value
        val target = state.entries.firstOrNull { it.id == id } ?: return@enqueue
        val now = clock()
        val updated = target.copy(lastOpenedAt = now, lastSeenAt = now)
        val entries = state.entries
            .map { if (it.id == id) updated else it }
            .sortedWith(CollabEntryOrder)
        if (!persistOrReport(entries)) return@enqueue

        _uiState.update {
            it.copy(
                entries = entries,
                screen = AppScreen.WEB,
                currentEntryId = id,
                message = null,
                storageError = null,
            )
        }
        persistNavigation(AppScreen.WEB, id)
    }

    fun renameEntry(id: String, name: String) = enqueue {
        val state = _uiState.value
        val target = state.entries.firstOrNull { it.id == id } ?: return@enqueue
        val normalizedName = name.trim().takeIf { it.isNotEmpty() }
        if (target.customName == normalizedName) return@enqueue

        val entries = state.entries.map {
            if (it.id == id) target.copy(customName = normalizedName) else it
        }
        if (!persistOrReport(entries)) return@enqueue

        _uiState.update {
            it.copy(
                entries = entries,
                storageError = null,
            )
        }
    }

    fun deleteEntry(id: String) = enqueue {
        val state = _uiState.value
        if (state.entries.none { it.id == id }) return@enqueue
        val entries = state.entries.filterNot { it.id == id }
        if (!persistOrReport(entries)) return@enqueue

        val currentId = state.currentEntryId
        val nextScreen: AppScreen
        val nextCurrentId: String?
        when {
            state.screen == AppScreen.WEB && currentId != null && currentId != id -> {
                nextScreen = AppScreen.WEB
                nextCurrentId = currentId
            }

            state.screen == AppScreen.SCANNER -> {
                nextScreen = AppScreen.SCANNER
                nextCurrentId = null
            }

            else -> {
                nextScreen = AppScreen.LIST
                nextCurrentId = null
            }
        }

        _uiState.update {
            it.copy(
                entries = entries,
                screen = nextScreen,
                currentEntryId = nextCurrentId,
                storageError = null,
            )
        }
        persistNavigation(nextScreen, nextCurrentId)
    }

    fun updatePageTitle(title: String) = enqueue {
        val state = _uiState.value
        if (state.screen != AppScreen.WEB) return@enqueue
        val currentId = state.currentEntryId ?: return@enqueue
        val target = state.entries.firstOrNull { it.id == currentId } ?: return@enqueue
        val pageTitle = CollabPageTitle.parse(title) ?: return@enqueue
        if (target.pageTitle == pageTitle) return@enqueue

        val now = clock()
        val updated = target.copy(pageTitle = pageTitle, lastSeenAt = now)
        val entries = state.entries
            .map { if (it.id == currentId) updated else it }
            .sortedWith(CollabEntryOrder)
        if (!persistOrReport(entries)) return@enqueue

        _uiState.update {
            it.copy(
                entries = entries,
                storageError = null,
            )
        }
    }

    fun consumeMessage() = enqueue {
        _uiState.update { state ->
            if (state.message == null) state else state.copy(message = null)
        }
    }

    private suspend fun loadInitialEntries() {
        val loaded = try {
            repository.load()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            _uiState.update {
                it.copy(
                    entries = emptyList(),
                    screen = AppScreen.LIST,
                    currentEntryId = null,
                    loading = false,
                    storageError = e.asStorageError(load = true),
                )
            }
            persistNavigation(AppScreen.LIST, null)
            return
        }

        val sortedEntries = loaded.sortedWith(CollabEntryOrder)
        _uiState.update { state ->
            val nextScreen = when {
                state.screen != AppScreen.WEB -> state.screen
                sortedEntries.any { it.id == state.currentEntryId } -> AppScreen.WEB
                else -> AppScreen.LIST
            }
            val nextCurrentId = if (nextScreen == AppScreen.WEB) state.currentEntryId else null
            state.copy(
                entries = sortedEntries,
                screen = nextScreen,
                currentEntryId = nextCurrentId,
                loading = false,
                storageError = null,
            )
        }
        val current = _uiState.value
        persistNavigation(current.screen, current.currentEntryId)
    }

    private suspend fun persistOrReport(entries: List<CollabEntry>): Boolean {
        return try {
            repository.save(entries)
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            _uiState.update { it.copy(storageError = e.asStorageError(load = false)) }
            false
        }
    }

    private fun persistNavigation(screen: AppScreen, currentEntryId: String?) {
        savedStateHandle[KEY_SCREEN] = screen.name
        savedStateHandle[KEY_CURRENT_ENTRY_ID] = currentEntryId
    }

    private fun Throwable.asStorageError(load: Boolean): String {
        val detail = (this as? CollabStorageException)?.message?.trim()
        if (!detail.isNullOrEmpty()) return detail
        return if (load) LOAD_ERROR_MESSAGE else SAVE_ERROR_MESSAGE
    }

    private fun enqueue(action: suspend () -> Unit) {
        scope.launch {
            mutex.withLock {
                action()
            }
        }
    }

    companion object {
        const val KEY_SCREEN = "screen"
        const val KEY_CURRENT_ENTRY_ID = "currentEntryId"

        private const val INVALID_LINK_MESSAGE =
            "This QR code is not a valid omp collab link."
        private const val LOAD_ERROR_MESSAGE =
            "Couldn't read saved collab links. Saved data was left untouched."
        private const val SAVE_ERROR_MESSAGE =
            "Couldn't save changes. Your saved links were left untouched."
    }
}

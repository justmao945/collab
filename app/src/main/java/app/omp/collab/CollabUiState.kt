package app.omp.collab

import kotlinx.serialization.Serializable

@Serializable
data class CollabEntry(
    val id: String,
    val url: String,
    val customName: String? = null,
    val pageTitle: String? = null,
    val createdAt: Long,
    val lastOpenedAt: Long = 0L,
    val lastSeenAt: Long = 0L,
) {
    val displayName: String
        get() = customName?.takeIf { it.isNotBlank() }
            ?: pageTitle?.takeIf { it.isNotBlank() }
            ?: DEFAULT_DISPLAY_NAME

    companion object {
        const val DEFAULT_DISPLAY_NAME = "Collab"
    }
}

enum class AppScreen {
    LIST,
    SCANNER,
    WEB,
}

data class CollabUiState(
    val entries: List<CollabEntry> = emptyList(),
    val screen: AppScreen = AppScreen.LIST,
    val currentEntryId: String? = null,
    val message: String? = null,
    val loading: Boolean = true,
    val storageError: String? = null,
) {
    val currentEntry: CollabEntry?
        get() = currentEntryId?.let { id -> entries.firstOrNull { it.id == id } }
}

package app.omp.collab.data

import app.omp.collab.CollabEntry

/**
 * Persistent storage boundary for collab entries. All operations may switch to an IO dispatcher
 * internally; callers invoke them from a coroutine.
 */
interface CollabRepository {
    suspend fun load(): List<CollabEntry>

    suspend fun save(entries: List<CollabEntry>)
}

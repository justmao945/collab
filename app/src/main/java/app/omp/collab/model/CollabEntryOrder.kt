package app.omp.collab.model

import app.omp.collab.CollabEntry

/**
 * Most recently opened entries first; entries that have never been opened fall back to their
 * most recent creation / seen timestamp. ID is the final deterministic tie-breaker.
 */
internal val CollabEntryOrder: Comparator<CollabEntry> =
    compareByDescending<CollabEntry> { it.lastOpenedAt }
        .thenByDescending { maxOf(it.lastSeenAt, it.createdAt) }
        .thenByDescending { it.createdAt }
        .thenBy { it.id }

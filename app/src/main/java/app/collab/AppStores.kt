package app.collab

import app.collab.data.ChatStore
import app.collab.data.ContextStore
import app.collab.data.DocumentStore
import app.collab.data.MemoryStore
import app.collab.data.NodeCacheStore
import app.collab.data.ScheduleStore
import app.collab.data.SettingsStore
import app.collab.data.TodoStore
import app.collab.data.WorkerSummaryStore
import app.collab.db.CollabDatabase
import app.collab.director.DirectorTools

class AppStores(
    val database: CollabDatabase,
    val chat: ChatStore,
    val context: ContextStore,
    val todos: TodoStore,
    val documents: DocumentStore,
    val settings: SettingsStore,
    val cache: NodeCacheStore,
    val tools: DirectorTools,
    val workers: WorkerSummaryStore,
    val memory: MemoryStore,
    val schedules: ScheduleStore,
)

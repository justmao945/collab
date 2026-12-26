package app.collab

import app.collab.db.DocumentEntity
import app.collab.db.DocumentSummary
import app.collab.db.TimelineMessageEntity
import app.collab.data.SyncCursor
import app.collab.db.TodoEntity
import app.collab.director.PendingTaskCancelRequest
import app.collab.model.AgentSettings
import app.collab.model.ChildProfile
import app.collab.model.ModelInfo
import app.collab.model.PairedServer
import app.collab.model.ProjectInfo
import app.collab.model.WorkerSnapshot
import app.collab.model.STATUS_RUNNING
import app.collab.net.SyncStatus

sealed interface AppRoute {
    data object Chat : AppRoute
    data object Tasks : AppRoute
    data class WorkerDetail(val workerId: String) : AppRoute
    data object Documents : AppRoute
    data class DocumentPreview(val documentId: String) : AppRoute
    data class DocumentEditor(val documentId: String?) : AppRoute
    data object Settings : AppRoute
    data object LargeModels : AppRoute
    data object Agent : AppRoute
    data object ChildAgents : AppRoute
    data class ChildProfileEdit(val profileId: String?) : AppRoute
    data object Server : AppRoute
    data object PairScanner : AppRoute
}

object RouteCodec {
    fun encode(route: AppRoute): String = when (route) {
        AppRoute.Chat -> "chat"
        AppRoute.Tasks -> "tasks"
        is AppRoute.WorkerDetail -> "worker:${route.workerId}"
        AppRoute.Documents -> "documents"
        is AppRoute.DocumentPreview -> "docpreview:${route.documentId}"
        is AppRoute.DocumentEditor -> "docedit:${route.documentId.orEmpty()}"
        AppRoute.Settings -> "settings"
        AppRoute.LargeModels -> "settings:models"
        AppRoute.Agent -> "settings:agent"
        AppRoute.ChildAgents -> "settings:agents"
        is AppRoute.ChildProfileEdit -> "settings:agent-edit:${route.profileId.orEmpty()}"
        AppRoute.Server -> "settings:server"
        AppRoute.PairScanner -> "pair"
    }

    fun decode(value: String?): AppRoute {
        val raw = value.orEmpty()
        return when {
            raw == "tasks" -> AppRoute.Tasks
            raw.startsWith("worker:") -> AppRoute.WorkerDetail(raw.removePrefix("worker:"))
            raw == "documents" -> AppRoute.Documents
            raw.startsWith("docpreview:") -> AppRoute.DocumentPreview(raw.removePrefix("docpreview:"))
            raw.startsWith("docedit:") -> AppRoute.DocumentEditor(
                raw.removePrefix("docedit:").takeIf { it.isNotEmpty() },
            )
            raw == "settings" -> AppRoute.Settings
            raw == "settings:models" -> AppRoute.LargeModels
            raw == "settings:agent" -> AppRoute.Agent
            raw == "settings:agents" -> AppRoute.ChildAgents
            raw.startsWith("settings:agent-edit:") -> AppRoute.ChildProfileEdit(
                raw.removePrefix("settings:agent-edit:").takeIf { it.isNotEmpty() },
            )
            raw == "settings:server" -> AppRoute.Server
            raw == "pair" -> AppRoute.PairScanner
            else -> AppRoute.Chat
        }
    }

    fun parent(route: AppRoute): AppRoute? = when (route) {
        AppRoute.Chat -> null
        AppRoute.Tasks -> AppRoute.Chat
        is AppRoute.WorkerDetail -> AppRoute.Tasks
        AppRoute.Documents -> AppRoute.Chat
        is AppRoute.DocumentPreview -> AppRoute.Documents
        is AppRoute.DocumentEditor -> if (route.documentId != null) {
            AppRoute.DocumentPreview(route.documentId)
        } else {
            AppRoute.Documents
        }
        AppRoute.Settings -> AppRoute.Chat
        AppRoute.LargeModels -> AppRoute.Settings
        AppRoute.Agent -> AppRoute.Settings
        AppRoute.ChildAgents -> AppRoute.Agent
        is AppRoute.ChildProfileEdit -> AppRoute.ChildAgents
        AppRoute.Server -> AppRoute.Settings
        AppRoute.PairScanner -> AppRoute.Server
    }
}

data class TimelineItem(
    val id: String,
    val role: String,
    val kind: String,
    val content: String,
    val createdAt: Long,
    val status: String,
    val refId: String? = null,
    val title: String? = null,
    val reasoning: String? = null,
    val streaming: Boolean = false,
)

enum class ComposerAction { FUNCTIONS, SEND, STOP }

enum class FunctionItem { TASKS, DOCUMENTS, SETTINGS }

object UiLogic {
    fun composerAction(draft: String, directorRunning: Boolean): ComposerAction = when {
        directorRunning -> ComposerAction.STOP
        draft.isNotBlank() -> ComposerAction.SEND
        else -> ComposerAction.FUNCTIONS
    }

    /** Exactly three craft grid items: Tasks, Documents, Settings. No fourth feature. */
    val functionItems: List<FunctionItem> = listOf(
        FunctionItem.TASKS,
        FunctionItem.DOCUMENTS,
        FunctionItem.SETTINGS,
    )

    fun runningBadgeCount(workers: List<WorkerSnapshot>): Int =
        workers.count { it.status == STATUS_RUNNING }

    /**
     * Workers arrive in the server's immutable creation/list order (persisted by cache ordinal).
     * Never re-sort by millisecond timestamps or ids: same-millisecond workers must keep their
     * authoritative order through snapshots, events, Room and UI.
     */
    fun orderWorkers(workers: List<WorkerSnapshot>): List<WorkerSnapshot> = workers

    fun visibleProfiles(profiles: List<ChildProfile>): List<ChildProfile> =
        profiles.filterNot { it.archived }
            .sortedWith(compareBy<ChildProfile> { it.name.lowercase() }.thenBy { it.id })

    fun profileEffortOptions(model: ModelInfo?, currentEffort: String): List<String> {
        val base = linkedSetOf("")
        model?.efforts?.forEach { effort ->
            if (effort.isNotBlank()) base += effort
        }
        if (currentEffort.isNotBlank()) base += currentEffort
        return base.toList()
    }

    fun modelEffortText(
        modelAlias: String,
        modelName: String?,
        effort: String?,
        models: List<ModelInfo>,
        defaultEffortLabel: String = "default",
    ): String {
        val catalog = models.firstOrNull { it.alias == modelAlias }
        val displayName = modelName?.takeIf { it.isNotBlank() }
            ?: catalog?.name?.takeIf { it.isNotBlank() }
            ?: modelAlias.ifBlank { "—" }
        val effectiveEffort = effort?.takeIf { it.isNotBlank() }
            ?: catalog?.defaultEffort?.takeIf { it.isNotBlank() }
            ?: defaultEffortLabel
        return "$displayName · $effectiveEffort"
    }

    fun mergeTimeline(
        messages: List<TimelineMessageEntity>,
        streamingText: String,
        streamingReasoning: String,
    ): List<TimelineItem> {
        val items = messages.map { message ->
            TimelineItem(
                id = message.id,
                role = message.role,
                kind = message.kind,
                content = message.content,
                createdAt = message.createdAt,
                status = message.status,
                refId = message.refId,
                title = message.title,
                reasoning = message.reasoning,
            )
        }.toMutableList()
        if (streamingText.isNotEmpty() || streamingReasoning.isNotEmpty()) {
            val last = items.lastOrNull()
            if (last == null || last.role != "assistant" || last.content != streamingText) {
                items += TimelineItem(
                    id = "__streaming__",
                    role = "assistant",
                    kind = "chat",
                    content = streamingText,
                    createdAt = Long.MAX_VALUE,
                    status = "streaming",
                    reasoning = streamingReasoning,
                    streaming = true,
                )
            }
        }
        return items
    }
}

data class CollabUiState(
    val loading: Boolean = true,
    val databaseFailure: String? = null,
    val route: AppRoute = AppRoute.Chat,
    val draft: String = "",
    val timeline: List<TimelineItem> = emptyList(),
    val directorRunning: Boolean = false,
    val streamingText: String = "",
    val streamingReasoning: String = "",
    val todo: List<TodoEntity> = emptyList(),
    val documents: List<DocumentEntity> = emptyList(),
    val documentsLoaded: Boolean = false,
    val workers: List<WorkerSnapshot> = emptyList(),
    val profiles: List<ChildProfile> = emptyList(),
    val models: List<ModelInfo> = emptyList(),
    val projects: List<ProjectInfo> = emptyList(),
    val pairedServer: PairedServer? = null,
    val syncStatus: SyncStatus = SyncStatus(),
    val syncCursor: SyncCursor = SyncCursor(),
    val agentSettings: AgentSettings = AgentSettings(),
    val kimiKeyPresent: Boolean = false,
    val kimiKeyLoaded: String? = null,
    val kimiKeyLoadedReady: Boolean = false,
    val kimiTestRunning: Boolean = false,
    val kimiTestStatus: UiText? = null,
    val pairing: Boolean = false,
    val pairingOrigin: String? = null,
    val pairingError: UiText? = null,
    val pairingResetRequired: Boolean = false,
    val pendingTaskCancel: PendingTaskCancelRequest? = null,
    val message: UiText? = null,
) {
    val documentSummaries: List<DocumentSummary>
        get() = documents.map { DocumentSummary(it.id, it.title, it.version, it.createdAt, it.updatedAt) }

    fun worker(workerId: String): WorkerSnapshot? = workers.firstOrNull { it.id == workerId }
}

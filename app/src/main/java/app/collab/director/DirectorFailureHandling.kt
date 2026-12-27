package app.collab.director

import app.collab.data.ChatStore
import app.collab.data.ContextStore
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withContext

internal suspend fun discardDirectorTrigger(
    trigger: DirectorTrigger,
    chat: ChatStore,
) {
    when (trigger) {
        is DirectorTrigger.Prompt -> runCatching { chat.markPromptCancelled(trigger.promptId) }
        is DirectorTrigger.WorkerDone -> runCatching { chat.markTriggerConsumed(trigger.key) }
    }
}

internal suspend fun handleDirectorCancellation(
    trigger: DirectorTrigger,
    chat: ChatStore,
    contextStore: ContextStore,
    state: MutableStateFlow<DirectorState>,
    activePrefix: String,
    activeRound: Int,
    clock: () -> Long,
) {
    val partial = state.value.streamingText
    withContext(NonCancellable) {
        if (partial.isNotBlank() && activePrefix.isNotBlank()) {
            runCatching {
                chat.upsertAssistantMessage(
                    id = "stopped:$activePrefix:$activeRound",
                    content = partial,
                    status = ChatStore.STATUS_STOPPED,
                    createdAt = clock(),
                )
            }
        }
        runCatching { contextStore.loadRepairedAndPersist() }
        when (trigger) {
            is DirectorTrigger.Prompt -> runCatching { chat.markPromptCancelled(trigger.promptId) }
            is DirectorTrigger.WorkerDone -> runCatching { chat.markTriggerConsumed(trigger.key) }
        }
    }
}

internal suspend fun handleDirectorFailure(
    trigger: DirectorTrigger,
    chat: ChatStore,
    contextStore: ContextStore,
    clock: () -> Long,
    error: Exception,
) {
    runCatching { contextStore.loadRepairedAndPersist() }
    val message = error.message?.take(600).orEmpty()
    when (trigger) {
        is DirectorTrigger.Prompt -> {
            runCatching {
                chat.upsertAssistantMessage(
                    id = "error:${trigger.promptId}",
                    content = message,
                    status = ChatStore.STATUS_ERROR,
                    createdAt = clock(),
                )
                chat.markPromptDone(trigger.promptId)
            }
        }

        is DirectorTrigger.WorkerDone -> {
            runCatching {
                if (message.isNotBlank()) {
                    chat.upsertAssistantMessage(
                        id = "error:worker:${trigger.key}",
                        content = message,
                        status = ChatStore.STATUS_ERROR,
                        createdAt = clock(),
                    )
                }
                chat.markTriggerConsumed(trigger.key)
            }
        }
    }
}

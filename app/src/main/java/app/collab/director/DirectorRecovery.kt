package app.collab.director

import app.collab.data.ChatStore
import app.collab.data.ContextStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update

/**
 * Loads the persisted context after process start. Corrupt context stays untouched and is
 * surfaced as a visible error row; prompts/triggers are only requeued after a healthy load.
 */
internal suspend fun recoverDirectorContext(
    chat: ChatStore,
    contextStore: ContextStore,
    state: MutableStateFlow<DirectorState>,
    clock: () -> Long,
    generation: Long,
    enqueue: (DirectorTrigger) -> Unit,
) {
    val loaded = try {
        contextStore.loadRepairedAndPersist()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        runCatching {
            chat.upsertAssistantMessage(
                id = "error:context",
                content = e.message?.take(600).orEmpty(),
                status = ChatStore.STATUS_ERROR,
                createdAt = clock(),
            )
        }
        return
    }
    runCatching {
        state.update {
            it.copy(
                lastPromptTokens = loaded.lastPromptTokens.takeIf { tokens -> tokens > 0 },
                lastCachedPromptTokens = null,
            )
        }
        chat.resetRunningPromptsToPending()
        val prompts = chat.listActivePrompts()
        for (prompt in prompts) {
            if (prompt.status == ChatStore.PROMPT_CANCELLED) continue
            // Legacy scheduled prompts from before the standalone schedule agent are cancelled,
            // never re-run through Director chat.
            if (chat.cancelLegacyScheduledPrompt(prompt.id)) continue
            enqueue(DirectorTrigger.Prompt(prompt.id, generation))
        }
        for (trigger in chat.listUnconsumedTriggers()) {
            enqueue(DirectorTrigger.WorkerDone(trigger.key, trigger.workerId, generation))
        }
    }
}

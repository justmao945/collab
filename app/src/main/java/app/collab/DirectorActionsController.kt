package app.collab

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** UI actions and settings-KV collectors for memory, schedules, approval gate and budgets. */
class DirectorActionsController(
    private val container: AppContainer,
    private val scope: CoroutineScope,
    private val update: ((CollabUiState) -> CollabUiState) -> Unit,
    private val setMessage: (UiText) -> Unit,
) {
    private val jobs = mutableListOf<Job>()

    fun attach(stores: AppStores) {
        jobs.forEach { it.cancel() }
        jobs.clear()
        launchCollector {
            stores.settings.observeAutoApprove().collect { value ->
                update { it.copy(autoApprove = value) }
            }
        }
        launchCollector {
            stores.settings.observeTokenBudget().collect { value ->
                update { it.copy(tokenBudget = value) }
            }
        }
        launchCollector {
            stores.memory.observe().collect { data ->
                update { it.copy(memory = data) }
            }
        }
        launchCollector {
            stores.schedules.observe().collect { list ->
                update { it.copy(schedules = list) }
            }
        }
    }

    fun detach() {
        jobs.forEach { it.cancel() }
        jobs.clear()
    }

    private fun launchCollector(block: suspend () -> Unit) {
        jobs += scope.launch {
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // The encrypted database may close while the ViewModel is torn down on reset.
            }
        }
    }

    fun stop() {
        scope.launch { container.stopDirector().onFailure(::report) }
    }

    fun retry(promptId: String) {
        scope.launch { container.retryPrompt(promptId).onFailure(::report) }
    }

    fun approve(requestId: String) {
        container.approvalConfirmation.approve(requestId)
    }

    fun decline(requestId: String) {
        container.approvalConfirmation.decline(requestId)
    }

    fun setAutoApprove(enabled: Boolean) {
        scope.launch { container.setAutoApprove(enabled).onFailure(::report) }
    }

    fun setTokenBudget(tokens: Int) {
        scope.launch { container.setTokenBudget(tokens).onFailure(::report) }
    }

    fun deleteMemory(projectId: String?, key: String) {
        scope.launch { container.deleteMemoryEntry(projectId, key).onFailure(::report) }
    }

    fun setScheduleEnabled(id: String, enabled: Boolean) {
        scope.launch { container.setScheduleEnabled(id, enabled).onFailure(::report) }
    }

    fun deleteSchedule(id: String) {
        scope.launch { container.deleteSchedule(id).onFailure(::report) }
    }

    private fun report(error: Throwable) {
        setMessage(uiErrorText(error))
    }
}

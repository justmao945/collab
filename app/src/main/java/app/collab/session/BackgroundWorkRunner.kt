package app.collab.session

data class BackgroundRunOutcome(
    val polledNodes: Int = 0,
    val schedulesStarted: Int = 0,
    val schedulesSkippedBusy: Boolean = false,
)

/**
 * One periodic background pass:
 * 1. Only while tracked active workers exist, perform one bounded summary poll per paired node
 *    (terminal transitions flow through the same sync-controller callback as foreground polling).
 * 2. Evaluate due scheduled tasks only when the local Director is idle; otherwise skip so the
 *    next cycle retries. Built-in memory consolidation is one of those schedules.
 */
class BackgroundWorkRunner(
    private val hasTrackedActiveWorkers: suspend () -> Boolean,
    private val pairedNodeIds: suspend () -> List<String>,
    private val pollNode: suspend (String) -> Unit,
    private val isDirectorBusy: () -> Boolean,
    private val runDueSchedules: suspend (Long) -> Int,
    private val now: () -> Long = System::currentTimeMillis,
) {
    suspend fun run(): BackgroundRunOutcome {
        var polled = 0
        if (runCatching { hasTrackedActiveWorkers() }.getOrDefault(false)) {
            for (nodeId in runCatching { pairedNodeIds() }.getOrDefault(emptyList())) {
                runCatching { pollNode(nodeId) }
                polled++
            }
        }
        if (isDirectorBusy()) {
            return BackgroundRunOutcome(
                polledNodes = polled,
                schedulesStarted = 0,
                schedulesSkippedBusy = true,
            )
        }
        val nowMs = now()
        val started = runCatching { runDueSchedules(nowMs) }.getOrDefault(0)
        return BackgroundRunOutcome(
            polledNodes = polled,
            schedulesStarted = started,
        )
    }
}

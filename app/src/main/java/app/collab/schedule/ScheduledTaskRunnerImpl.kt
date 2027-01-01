package app.collab.schedule

import app.collab.data.ScheduleStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/**
 * Runs each due enabled schedule serially to completion through the standalone
 * [ScheduledTaskAgent] and records real status/report in [ScheduleStore]. Independent of
 * Director's chat state: schedules never enter Director's queue or visible timeline.
 */
class ScheduledTaskRunnerImpl(
    private val schedules: ScheduleStore,
    private val agent: ScheduledTaskAgent,
    private val clock: () -> Long = System::currentTimeMillis,
) : ScheduledTaskRunner {
    override suspend fun runDueSchedules(now: Long): Int {
        var executed = 0
        for (entry in schedules.due(now)) {
            val started = schedules.markStarted(entry.id, now) ?: continue
            executed++
            val result = try {
                agent.run(started)
            } catch (e: CancellationException) {
                withContext(NonCancellable) {
                    runCatching {
                        schedules.markFinished(
                            entry.id,
                            ScheduleEntry.STATUS_STOPPED,
                            STOPPED_REPORT,
                            finishedAt(now),
                        )
                    }
                }
                throw e
            } catch (e: Exception) {
                ScheduledTaskResult(
                    success = false,
                    report = "定时任务失败：${redactAgentError("运行异常", e)}",
                    toolCalls = 0,
                )
            }
            withContext(NonCancellable) {
                runCatching {
                    schedules.markFinished(
                        entry.id,
                        if (result.success) ScheduleEntry.STATUS_SUCCESS else ScheduleEntry.STATUS_ERROR,
                        result.report,
                        finishedAt(now),
                    )
                }
            }
        }
        return executed
    }

    private fun finishedAt(now: Long): Long = maxOf(now, clock())

    companion object {
        private const val STOPPED_REPORT = "上次运行被中断（进程退出或重启）"
    }
}

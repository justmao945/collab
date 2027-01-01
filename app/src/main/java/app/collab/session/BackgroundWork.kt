package app.collab.session

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequest
import androidx.work.WorkManager
import app.collab.MainActivity
import app.collab.R
import app.collab.data.SettingsStore
import app.collab.director.DirectorEngine
import app.collab.model.WorkerSummary
import java.util.concurrent.TimeUnit

/**
 * Periodic background completion poll (15 min, 5 min flex) plus the "tasks" notification channel.
 * The worker itself is a cheap no-op when no tracked active workers exist; only schedule
 * evaluation runs on every cycle.
 */
object BackgroundWork {
    const val UNIQUE_PERIODIC_WORK = "collab-bg-completion-v2"
    private const val LEGACY_UNIQUE_PERIODIC_WORK = "collab-bg-completion"
    const val TASKS_CHANNEL_ID = "tasks"
    const val EXTRA_WORKER_ID = "app.collab.extra.worker_id"
    const val PERIOD_MINUTES = 15L
    const val FLEX_MINUTES = 5L
    private const val NOTIFICATION_BASE_ID = 5200

    fun ensureScheduled(context: Context) {
        val constraints = Constraints.Builder()
            .setRequiredNetworkType(NetworkType.CONNECTED)
            .build()
        val request = PeriodicWorkRequest.Builder(
            BgSyncWorker::class.java,
            PERIOD_MINUTES,
            TimeUnit.MINUTES,
            FLEX_MINUTES,
            TimeUnit.MINUTES,
        ).setConstraints(constraints)
            .setInitialDelay(PERIOD_MINUTES, TimeUnit.MINUTES)
            .build()
        runCatching {
            val manager = WorkManager.getInstance(context.applicationContext)
            // Retire the old unconstrained periodic work so only the network-bound v2 remains.
            manager.cancelUniqueWork(LEGACY_UNIQUE_PERIODIC_WORK)
            manager.enqueueUniquePeriodicWork(
                UNIQUE_PERIODIC_WORK,
                ExistingPeriodicWorkPolicy.KEEP,
                request,
            )
        }
    }

    fun notifier(context: Context, settings: SettingsStore): WorkerCompletionNotifier {
        val appContext = context.applicationContext
        return WorkerCompletionNotifier(
            store = SettingsNotificationDedupeStore(settings),
            post = { worker -> postWorkerFinished(appContext, worker) },
        )
    }

    /** Same terminal path as foreground polling: persist the one-shot trigger, then notify once. */
    suspend fun handleTerminal(
        director: DirectorEngine,
        notifier: WorkerCompletionNotifier,
        worker: WorkerSummary,
    ) {
        director.onWorkerCompletion(worker)
        notifier.notifyCompleted(worker)
    }

    fun postWorkerFinished(context: Context, worker: WorkerSummary) {
        runCatching {
            val manager = context.getSystemService(NotificationManager::class.java) ?: return
            ensureTasksChannel(context, manager)
            val name = worker.name.takeIf { it.isNotBlank() } ?: worker.id
            val notification = NotificationCompat.Builder(context, TASKS_CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle(context.getString(R.string.notif_worker_finished_title, name))
                .setContentText(context.getString(R.string.notif_worker_finished_text, worker.status))
                .setAutoCancel(true)
                .setOnlyAlertOnce(true)
                .setCategory(NotificationCompat.CATEGORY_STATUS)
                .setContentIntent(workerContentIntent(context, worker))
                .build()
            val id = NOTIFICATION_BASE_ID + (worker.id.hashCode() and 0x0FFFFFFF)
            manager.notify(id, notification)
        }
    }

    /** Blocking WorkManager query for the diagnostics report; call from an IO dispatcher. */
    fun workState(context: Context): String = runCatching {
        val infos = WorkManager.getInstance(context.applicationContext)
            .getWorkInfosForUniqueWork(UNIQUE_PERIODIC_WORK)
            .get()
        val info = infos.firstOrNull() ?: return@runCatching "not scheduled"
        "periodic ${info.state.name.lowercase()}"
    }.getOrDefault("unavailable")

    private fun ensureTasksChannel(context: Context, manager: NotificationManager) {
        if (manager.getNotificationChannel(TASKS_CHANNEL_ID) != null) return
        val channel = NotificationChannel(
            TASKS_CHANNEL_ID,
            context.getString(R.string.notif_tasks_channel_name),
            NotificationManager.IMPORTANCE_DEFAULT,
        ).apply {
            description = context.getString(R.string.notif_tasks_channel_description)
        }
        manager.createNotificationChannel(channel)
    }

    private fun workerContentIntent(context: Context, worker: WorkerSummary): PendingIntent {
        val intent = Intent(context, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            .putExtra(EXTRA_WORKER_ID, worker.id)
        return PendingIntent.getActivity(
            context,
            worker.id.hashCode(),
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }
}

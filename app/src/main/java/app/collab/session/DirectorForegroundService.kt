package app.collab.session

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import app.collab.MainActivity
import app.collab.R

/**
 * Best-effort foreground service while the Director is running or waiting for worker completion
 * triggers. It stops itself as soon as the Director and active workers are idle. Android and OEM
 * process management can still stop the process; this is not an impossible liveness guarantee.
 */
class DirectorForegroundService : Service() {
    override fun onCreate() {
        super.onCreate()
        serviceAlive = true
        ensureChannel()
        // Start foreground immediately in onCreate as well as onStartCommand. A stop requested while
        // startForegroundService() is still pending must never leave Android waiting for startForeground.
        enterForeground()
        if (!wantForeground) {
            stopSelf()
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        enterForeground()
        if (!wantForeground) {
            stopSelf()
        }
        return START_NOT_STICKY
    }

    private fun enterForeground() {
        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(getString(R.string.director_notification_title))
            .setContentText(getString(R.string.director_notification_text))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setContentIntent(contentIntent())
            .build()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        stopSelf()
    }

    override fun onDestroy() {
        serviceAlive = false
        stopForeground(STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = getSystemService(NotificationManager::class.java) ?: return
        if (manager.getNotificationChannel(CHANNEL_ID) != null) return
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.director_notification_channel),
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = getString(R.string.director_notification_channel_description)
            setShowBadge(false)
        }
        manager.createNotificationChannel(channel)
    }

    private fun contentIntent(): PendingIntent {
        val intent = Intent(this, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        return PendingIntent.getActivity(
            this,
            0,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    companion object {
        const val CHANNEL_ID = "director_activity"
        const val NOTIFICATION_ID = 4201

        @Volatile
        private var wantForeground = false

        @Volatile
        private var serviceAlive = false

        fun isRunning(): Boolean = serviceAlive

        fun start(context: Context) {
            val alreadyRunning = serviceAlive && wantForeground
            wantForeground = true
            if (alreadyRunning) return
            runCatching {
                ContextCompat.startForegroundService(
                    context,
                    Intent(context, DirectorForegroundService::class.java),
                )
            }
        }

        fun stop(context: Context) {
            wantForeground = false
            // If the start is still pending, let onCreate/onStartCommand call startForeground()
            // first and then stopSelf(); calling stopService() ahead of that can leave Android's
            // startForegroundService() contract unsatisfied.
            if (serviceAlive) {
                runCatching {
                    context.stopService(Intent(context, DirectorForegroundService::class.java))
                }
            }
        }
    }
}

package app.collab.session

import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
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
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    override fun onCreate() {
        super.onCreate()
        activeInstance = this
        rememberContext(this)
        ensureChannel()
        // Start foreground immediately in onCreate as well as onStartCommand. A stop requested while
        // startForegroundService() is still pending must never leave Android waiting for startForeground.
        enterForeground()
        if (wantForeground) {
            state = State.RUNNING
            acquireLocks()
        } else {
            state = State.STOPPING
            releaseLocks()
            stopSelf()
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (state != State.STOPPING) {
            enterForeground()
            if (wantForeground) {
                state = State.RUNNING
                acquireLocks()
            } else {
                state = State.STOPPING
                releaseLocks()
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    /** Craft-style streaming keep-alive: partial CPU lock + high-perf Wi-Fi lock while active. */
    @SuppressLint("WifiManagerLeak")
    @Suppress("DEPRECATION")
    private fun acquireLocks() {
        val power = applicationContext.getSystemService(PowerManager::class.java)
        if (power != null) {
            val lock = wakeLock ?: power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKE_LOCK_TAG).also {
                it.setReferenceCounted(false)
                wakeLock = it
            }
            runCatching { lock.acquire(WAKE_LOCK_TIMEOUT_MS) }
        }
        val wifi = applicationContext.getSystemService(WifiManager::class.java)
        if (wifi != null) {
            val lock = wifiLock ?: wifi.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, WIFI_LOCK_TAG).also {
                it.setReferenceCounted(false)
                wifiLock = it
            }
            if (!lock.isHeld) runCatching { lock.acquire() }
        }
        mainHandler.removeCallbacks(lockRefreshRunnable)
        mainHandler.postDelayed(lockRefreshRunnable, LOCK_REFRESH_INTERVAL_MS)
    }

    private val lockRefreshRunnable = Runnable {
        if (wantForeground && state == State.RUNNING) acquireLocks()
    }

    private fun releaseLocks() {
        mainHandler.removeCallbacks(lockRefreshRunnable)
        runCatching { if (wakeLock?.isHeld == true) wakeLock?.release() }
        wakeLock = null
        runCatching { if (wifiLock?.isHeld == true) wifiLock?.release() }
        wifiLock = null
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
        // The OS timed this dataSync service out; do not let onDestroy auto-restart it.
        wantForeground = false
        state = State.STOPPING
        releaseLocks()
        stopSelf()
    }

    override fun onDestroy() {
        releaseLocks()
        val current = activeInstance === this
        if (current) activeInstance = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        val restart = current && state == State.STOPPING && wantForeground
        if (current) state = State.IDLE
        super.onDestroy()
        if (restart) requestReconcile()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun ensureChannel() {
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
        internal const val WAKE_LOCK_TAG = "Collab:director"
        internal const val WIFI_LOCK_TAG = "Collab:director-wifi"
        private const val WAKE_LOCK_TIMEOUT_MS = 30L * 60L * 1000L
        private const val LOCK_REFRESH_INTERVAL_MS = 10L * 60L * 1000L

        private enum class State { IDLE, STARTING, RUNNING, STOPPING }

        private val mainHandler = Handler(Looper.getMainLooper())

        @Volatile
        private var wantForeground = false

        @Volatile
        private var state = State.IDLE

        @Volatile
        private var appContext: Context? = null

        // Touched only on the main thread, like the service lifecycle callbacks themselves.
        private var activeInstance: DirectorForegroundService? = null

        fun isRunning(): Boolean = state == State.STARTING || state == State.RUNNING

        fun start(context: Context) {
            rememberContext(context)
            wantForeground = true
            requestReconcile()
        }

        fun stop(context: Context) {
            rememberContext(context)
            wantForeground = false
            requestReconcile()
        }

        private fun rememberContext(context: Context) {
            if (appContext == null) appContext = context.applicationContext
        }

        private fun requestReconcile() {
            mainHandler.post { reconcile() }
        }

        private fun reconcile() {
            val context = appContext ?: return
            when (state) {
                State.IDLE -> {
                    if (!wantForeground) return
                    val started = runCatching {
                        ContextCompat.startForegroundService(
                            context,
                            Intent(context, DirectorForegroundService::class.java),
                        )
                    }.isSuccess
                    state = if (started) State.STARTING else State.IDLE
                }

                State.RUNNING -> {
                    if (wantForeground) return
                    // Call stopService() only after this instance has called startForeground().
                    // While STARTING, onCreate/onStartCommand observes wantForeground=false and
                    // stops itself right after startForeground() instead. Stopping a service whose
                    // startForegroundService() request is still pending makes Android crash the app
                    // with ForegroundServiceDidNotStartInTimeException.
                    runCatching {
                        context.stopService(Intent(context, DirectorForegroundService::class.java))
                    }
                    state = State.STOPPING
                }

                State.STARTING, State.STOPPING -> Unit
            }
        }
    }
}

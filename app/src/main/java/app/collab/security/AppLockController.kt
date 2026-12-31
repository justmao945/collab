package app.collab.security

/**
 * Phone-local app lock state: disabled by default; when enabled the app locks on cold start and
 * when it returns from background after more than [backgroundLockAfterMs] (60 s).
 */
class AppLockController(
    private val clock: () -> Long = System::currentTimeMillis,
    private val backgroundLockAfterMs: Long = BACKGROUND_LOCK_AFTER_MS,
) {
    @Volatile
    var enabled: Boolean = false
        private set

    @Volatile
    var locked: Boolean = false
        private set

    @Volatile
    private var backgroundedAt: Long? = null

    fun setEnabled(value: Boolean) {
        enabled = value
        if (!value) {
            locked = false
            backgroundedAt = null
        }
    }

    fun onColdStart() {
        locked = enabled
        backgroundedAt = null
    }

    fun onBackground() {
        backgroundedAt = clock()
    }

    fun onForeground() {
        val since = backgroundedAt ?: return
        backgroundedAt = null
        if (enabled && clock() - since > backgroundLockAfterMs) locked = true
    }

    fun unlock() {
        locked = false
        backgroundedAt = null
    }

    companion object {
        const val BACKGROUND_LOCK_AFTER_MS = 60_000L
    }
}

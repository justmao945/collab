package app.collab.session

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import app.collab.net.NodeRouter
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex

/**
 * A validated internet path (new network or capability change) invalidates LAN cooldowns and
 * triggers one refresh. Re-entrant callbacks while a refresh is already running are skipped.
 */
class NetworkChangeHandler(
    private val scope: CoroutineScope,
    private val router: NodeRouter,
    private val refresh: suspend () -> Unit,
) {
    private val refreshMutex = Mutex()

    fun onValidatedNetworkAvailable() {
        scope.launch {
            if (!refreshMutex.tryLock()) return@launch
            try {
                router.clearLanCooldowns()
                runCatching { refresh() }
            } finally {
                refreshMutex.unlock()
            }
        }
    }
}

/** Registers a default [ConnectivityManager.NetworkCallback] for validated internet changes. */
class NetworkChangeMonitor(
    context: Context,
    router: NodeRouter,
    refresh: suspend () -> Unit,
) {
    private val appContext = context.applicationContext
    private val connectivity = appContext.getSystemService(ConnectivityManager::class.java)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val handler = NetworkChangeHandler(scope, router, refresh)
    private var registered = false

    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            if (isValidated(network)) handler.onValidatedNetworkAvailable()
        }

        override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
            if (isValidatedCapabilities(capabilities)) handler.onValidatedNetworkAvailable()
        }
    }

    fun start() {
        if (registered) return
        val manager = connectivity ?: return
        registered = runCatching { manager.registerDefaultNetworkCallback(callback) }.isSuccess
    }

    fun stop() {
        if (registered) {
            runCatching { connectivity?.unregisterNetworkCallback(callback) }
            registered = false
        }
        scope.cancel()
    }

    private fun isValidated(network: Network): Boolean =
        isValidatedCapabilities(connectivity?.getNetworkCapabilities(network))

    private fun isValidatedCapabilities(capabilities: NetworkCapabilities?): Boolean =
        capabilities != null &&
            capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
}

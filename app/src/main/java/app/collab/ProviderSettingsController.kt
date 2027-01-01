package app.collab

import app.collab.provider.ProviderCatalog
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * Local Director provider/model/key settings controller, split from the oversized ViewModel.
 * These settings are device-local and independent of the Agent Node.
 */
class ProviderSettingsController(
    private val container: AppContainer,
    private val scope: CoroutineScope,
    private val state: () -> CollabUiState,
    private val update: ((CollabUiState) -> CollabUiState) -> Unit,
    private val setMessage: (UiText) -> Unit,
    private val errorText: (Throwable?) -> UiText,
) {
    private val providerUsageLoadSeq = AtomicLong()
    private val providerUsageLoadTokens = ConcurrentHashMap<String, Long>()
    private val providerUsageFetchAt = ConcurrentHashMap<String, Long>()

    /** Popup freshness: refetch provider quota at most every ten minutes unless absent. */
    fun refreshProviderUsageIfStale(providerId: String) {
        val provider = runCatching { ProviderCatalog.require(providerId) }.getOrNull() ?: return
        val now = System.currentTimeMillis()
        val lastFetch = providerUsageFetchAt[provider.id]
        if (lastFetch != null && now - lastFetch < USAGE_STALE_MS) return
        providerUsageFetchAt[provider.id] = now
        val loadToken = providerUsageLoadSeq.incrementAndGet()
        providerUsageLoadTokens[provider.id] = loadToken
        scope.launch {
            val usage = container.fetchProviderUsage(provider.id).getOrNull() ?: return@launch
            update { current ->
                if (providerUsageLoadTokens[provider.id] != loadToken) return@update current
                current.copy(
                    providerUsage = current.providerUsage + (provider.id to ProviderUsageState.Ready(usage)),
                )
            }
        }
    }

    fun clearProviderUsageState() {
        providerUsageFetchAt.clear()
        providerUsageLoadTokens.clear()
    }

    fun loadApiKeysForEditing() {
        scope.launch {
            val loaded = ProviderCatalog.providers.mapNotNull { provider ->
                container.readApiKey(provider.id)?.let { key -> provider.id to key }
            }.toMap()
            update { it.copy(providerKeyLoaded = loaded, providerKeysLoadedReady = true) }
            val route = state().route
            if (route is AppRoute.ProviderDetail) loadProviderUsage(route.providerId)
        }
    }

    fun loadProviderUsage(providerId: String) {
        val provider = runCatching { ProviderCatalog.require(providerId) }.getOrNull() ?: return
        providerUsageFetchAt[provider.id] = System.currentTimeMillis()
        val loadToken = providerUsageLoadSeq.incrementAndGet()
        providerUsageLoadTokens[provider.id] = loadToken
        update { current ->
            val existing = current.providerUsage[provider.id]
            current.copy(
                providerUsage = current.providerUsage +
                    (provider.id to providerUsageWhileReloading(existing)),
            )
        }
        scope.launch {
            val result = container.fetchProviderUsage(provider.id)
            update { current ->
                if (providerUsageLoadTokens[provider.id] != loadToken) return@update current
                if (current.route != AppRoute.ProviderDetail(provider.id)) return@update current
                val error = result.exceptionOrNull()
                val usageState = when {
                    result.isSuccess -> ProviderUsageState.Ready(result.getOrThrow())
                    error is ClientError && error.code == "missing_api_key" ->
                        ProviderUsageState.NotConfigured
                    else -> ProviderUsageState.Error
                }
                current.copy(providerUsage = current.providerUsage + (provider.id to usageState))
            }
        }
    }

    fun saveApiKey(providerId: String, input: String) {
        val clean = input.trim()
        if (clean.isEmpty()) {
            setMessage(UiText(R.string.provider_key_required))
            return
        }
        scope.launch {
            val result = container.saveApiKey(clean, providerId)
            if (result.isSuccess) {
                val key = container.readApiKey(providerId)
                update {
                    it.copy(
                        providerKeyLoaded = if (key != null) {
                            it.providerKeyLoaded + (providerId to key)
                        } else {
                            it.providerKeyLoaded - providerId
                        },
                        providerKeysLoadedReady = true,
                    )
                }
                loadProviderUsage(providerId)
                setMessage(UiText(R.string.provider_key_saved))
            } else {
                setMessage(errorText(result.exceptionOrNull()))
            }
        }
    }

    fun clearApiKey(providerId: String) {
        scope.launch {
            val result = container.clearApiKey(providerId)
            if (result.isSuccess) {
                providerUsageLoadTokens.remove(providerId)
                update {
                    it.copy(
                        providerKeyLoaded = it.providerKeyLoaded - providerId,
                        providerKeysLoadedReady = true,
                        providerUsage = it.providerUsage + (providerId to ProviderUsageState.NotConfigured),
                        keyTestStatus = it.keyTestStatus - providerId,
                    )
                }
                setMessage(UiText(R.string.provider_key_cleared))
            } else {
                setMessage(errorText(result.exceptionOrNull()))
            }
        }
    }

    fun testApiKey(providerId: String, input: String) {
        update {
            it.copy(keyTestRunning = providerId, keyTestStatus = it.keyTestStatus - providerId)
        }
        scope.launch {
            val result = container.testApiKey(providerId, input)
            update { current ->
                val error = result.exceptionOrNull()
                val status = if (result.isSuccess) {
                    UiText(R.string.provider_test_success)
                } else if (error is ClientError && error.code == "missing_api_key") {
                    UiText(R.string.provider_test_no_key)
                } else {
                    val detail = error?.message?.take(200).orEmpty()
                    UiText(R.string.provider_test_failed, listOf(detail))
                }
                current.copy(
                    keyTestRunning = if (current.keyTestRunning == providerId) null else current.keyTestRunning,
                    keyTestStatus = current.keyTestStatus + (providerId to status),
                )
            }
        }
    }

    companion object {
        private const val USAGE_STALE_MS = 10 * 60 * 1000L
    }

    fun saveAgentSettings(
        providerId: String,
        modelId: String,
        effort: String,
        thresholdPercent: Int,
        onResult: (Result<Unit>) -> Unit = {},
    ) {
        scope.launch {
            val result = container.saveAgentSettings(providerId, modelId, effort, thresholdPercent)
            onResult(result)
        }
    }

    fun resetModelContext() {
        scope.launch {
            val result = container.resetModelContext()
            if (result.isSuccess) {
                setMessage(UiText(R.string.agent_reset_done))
            } else {
                setMessage(errorText(result.exceptionOrNull()))
            }
        }
    }
}

/** Keeps an already loaded usage card visible while a background refresh runs. */
internal fun providerUsageWhileReloading(existing: ProviderUsageState?): ProviderUsageState =
    if (existing is ProviderUsageState.Ready) existing else ProviderUsageState.Loading

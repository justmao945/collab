package app.collab.data

import app.collab.db.SettingsDao
import app.collab.db.SettingEntity
import app.collab.model.AgentSettings
import app.collab.model.ChildAgentExecutorId
import app.collab.model.ChildAgentExecutorPrefs
import app.collab.model.DEFAULT_AGENT_PROMPT
import app.collab.model.DEFAULT_THRESHOLD_PERCENT
import app.collab.model.DEFAULT_TOKEN_BUDGET
import app.collab.model.MAX_THRESHOLD_PERCENT
import app.collab.model.MAX_TOKEN_BUDGET
import app.collab.model.MIN_THRESHOLD_PERCENT
import app.collab.model.MIN_TOKEN_BUDGET
import app.collab.model.WallpaperIds
import app.collab.provider.ModelCatalog
import app.collab.provider.ProviderCatalog
import app.collab.storage.SecretBox
import java.util.UUID
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

class SettingsStore(
    private val dao: SettingsDao,
    private val secretBox: SecretBox,
) {
    private val sessionMutex = Mutex()
    private val childAgentMutex = Mutex()
    private val directorPrefsMutex = Mutex()

    fun observeAgentSettings(): Flow<AgentSettings> = dao.observeAll().map(::toAgentSettings)

    /** Phone-local child-agent executor preference for all tiers; defaults to builtin. */
    fun observeChildAgentExecutor(): Flow<ChildAgentExecutorId> =
        dao.observeAll().map(::toChildAgentExecutor)

    suspend fun getChildAgentExecutor(): ChildAgentExecutorId =
        toChildAgentExecutor(dao.observeAll().first())

    suspend fun setChildAgentExecutor(executor: ChildAgentExecutorId) {
        childAgentMutex.withLock {
            val next = ChildAgentExecutorPrefs.executor(executor)
            dao.put(SettingEntity(KEY_CHILD_AGENT_EXECUTOR, ChildAgentExecutorPrefs.encode(next)))
        }
    }

    /** Presence of each catalog provider's encrypted API key. */
    fun observeProviderKeyPresence(): Flow<Map<String, Boolean>> =
        dao.observeAll().map(::toProviderKeyPresence)

    fun observeWallpaper(): Flow<String> = dao.observeAll().map(::toWallpaperId)

    suspend fun getWallpaper(): String = toWallpaperId(dao.observeAll().first())

    suspend fun setWallpaper(id: String) {
        dao.put(SettingEntity(KEY_CHAT_WALLPAPER, WallpaperIds.normalize(id)))
    }

    fun observePairingResetNotice(): Flow<Boolean> = dao.observeAll().map { list ->
        list.any { it.key == KEY_PAIRING_RESET_FOR_HTTP && it.value == "1" }
    }

    /** Optional phone-local app lock; off by default. */
    fun observeAppLockEnabled(): Flow<Boolean> = observeSetting(KEY_APP_LOCK_ENABLED).map { it == "1" }

    suspend fun getAppLockEnabled(): Boolean = dao.get(KEY_APP_LOCK_ENABLED) == "1"

    suspend fun setAppLockEnabled(enabled: Boolean) {
        if (enabled) {
            dao.put(SettingEntity(KEY_APP_LOCK_ENABLED, "1"))
        } else {
            dao.delete(KEY_APP_LOCK_ENABLED)
        }
    }

    suspend fun clearPairingResetNotice() {
        dao.delete(KEY_PAIRING_RESET_FOR_HTTP)
    }

    suspend fun getAgentSettings(): AgentSettings = toAgentSettings(dao.observeAll().first())

    suspend fun saveAgentSettings(settings: AgentSettings) {
        // The Director prompt is always the built-in DEFAULT_AGENT_PROMPT, so only the model
        // route, effort and context threshold are persisted. No agent_prompt row is ever written.
        val provider = ProviderCatalog.require(settings.providerId)
        val model = ModelCatalog.require(provider.id, settings.modelId)
        val effort = settings.effort.trim()
        require(effort in model.efforts) { "Unsupported thinking effort: $effort" }
        dao.put(SettingEntity(KEY_DIRECTOR_PROVIDER, provider.id))
        dao.put(SettingEntity(KEY_DIRECTOR_MODEL, model.modelId))
        dao.put(SettingEntity(KEY_AGENT_EFFORT, effort))
        dao.put(
            SettingEntity(
                KEY_THRESHOLD_PERCENT,
                settings.contextThresholdPercent
                    .coerceIn(MIN_THRESHOLD_PERCENT, MAX_THRESHOLD_PERCENT)
                    .toString(),
            ),
        )
    }

    suspend fun hasApiKey(providerId: String = ModelCatalog.DEFAULT_PROVIDER_ID): Boolean =
        dao.get(apiKeySettingKey(providerId))?.isNotBlank() == true

    suspend fun saveApiKey(rawKey: String, providerId: String = ModelCatalog.DEFAULT_PROVIDER_ID) {
        val storageKey = apiKeySettingKey(providerId)
        val key = rawKey.trim()
        if (key.isEmpty()) {
            dao.delete(storageKey)
            return
        }
        require(key.length <= MAX_API_KEY_LENGTH) { "API key is too long" }
        require(!key.contains('\n') && !key.contains('\r')) { "API key must be a single line" }
        dao.put(SettingEntity(storageKey, secretBox.wrap(key)))
    }

    suspend fun readApiKey(providerId: String = ModelCatalog.DEFAULT_PROVIDER_ID): String? {
        val wrapped = dao.get(apiKeySettingKey(providerId))?.takeIf { it.isNotBlank() } ?: return null
        return secretBox.unwrapOrNull(wrapped)?.takeIf { it.isNotBlank() }
    }

    suspend fun clearApiKey(providerId: String = ModelCatalog.DEFAULT_PROVIDER_ID) {
        dao.delete(apiKeySettingKey(providerId))
    }

    /** Stable per-install conversation id used for providers that route by session header. */
    suspend fun getOrCreateSessionId(): String = sessionMutex.withLock {
        val existing = dao.get(KEY_DIRECTOR_SESSION_ID)?.trim()
        if (!existing.isNullOrEmpty()) return@withLock existing
        val created = UUID.randomUUID().toString()
        dao.put(SettingEntity(KEY_DIRECTOR_SESSION_ID, created))
        created
    }

    /** Generic phone-local settings-KV access used by JSON-backed local stores. */
    suspend fun getSetting(key: String): String? = dao.get(key)

    suspend fun putSetting(key: String, value: String) {
        dao.put(SettingEntity(key, value))
    }

    suspend fun deleteSetting(key: String) {
        dao.delete(key)
    }

    fun observeSetting(key: String): Flow<String?> =
        dao.observeAll().map { list -> list.firstOrNull { it.key == key }?.value }

    fun observeAutoApprove(): Flow<Boolean> = dao.observeAll().map(::toAutoApprove)

    suspend fun isAutoApprove(): Boolean = toAutoApprove(dao.observeAll().first())

    suspend fun setAutoApprove(enabled: Boolean) {
        directorPrefsMutex.withLock {
            dao.put(SettingEntity(KEY_DIRECTOR_AUTO_APPROVE, if (enabled) "1" else "0"))
        }
    }

    fun observeTokenBudget(): Flow<Int> = dao.observeAll().map(::toTokenBudget)

    suspend fun getTokenBudget(): Int = toTokenBudget(dao.observeAll().first())

    suspend fun setTokenBudget(tokens: Int) {
        require(tokens in MIN_TOKEN_BUDGET..MAX_TOKEN_BUDGET) {
            "Token budget must be $MIN_TOKEN_BUDGET..$MAX_TOKEN_BUDGET."
        }
        directorPrefsMutex.withLock {
            dao.put(SettingEntity(KEY_DIRECTOR_TOKEN_BUDGET, tokens.toString()))
        }
    }

    private fun apiKeySettingKey(providerId: String): String {
        val provider = ProviderCatalog.require(providerId)
        return when (provider.id) {
            ProviderCatalog.KIMI_CODE -> KEY_KIMI_API_KEY
            ProviderCatalog.OPENCODE_GO -> KEY_OPENCODE_GO_API_KEY
            else -> error("Unsupported model provider: ${provider.id}")
        }
    }

    private fun toProviderKeyPresence(settings: List<SettingEntity>): Map<String, Boolean> {
        val byKey = settings.associate { it.key to it.value }
        return ProviderCatalog.providers.associate { provider ->
            provider.id to !byKey[apiKeySettingKey(provider.id)].isNullOrBlank()
        }
    }

    private fun toWallpaperId(settings: List<SettingEntity>): String =
        WallpaperIds.normalize(settings.firstOrNull { it.key == KEY_CHAT_WALLPAPER }?.value)

    private fun toAutoApprove(settings: List<SettingEntity>): Boolean =
        settings.firstOrNull { it.key == KEY_DIRECTOR_AUTO_APPROVE }?.value == "1"

    private fun toTokenBudget(settings: List<SettingEntity>): Int =
        settings.firstOrNull { it.key == KEY_DIRECTOR_TOKEN_BUDGET }?.value?.toIntOrNull()
            ?.coerceIn(MIN_TOKEN_BUDGET, MAX_TOKEN_BUDGET)
            ?: DEFAULT_TOKEN_BUDGET

    private fun toChildAgentExecutor(settings: List<SettingEntity>): ChildAgentExecutorId {
        val byKey = settings.associate { it.key to it.value }
        return ChildAgentExecutorPrefs.decode(
            byKey[KEY_CHILD_AGENT_EXECUTOR],
            byKey[KEY_CHILD_AGENT_EXECUTORS_LEGACY],
        )
    }

    private fun toAgentSettings(settings: List<SettingEntity>): AgentSettings {
        val byKey = settings.associate { it.key to it.value }
        val provider = ProviderCatalog.resolve(byKey[KEY_DIRECTOR_PROVIDER])
        val model = ModelCatalog.resolve(provider.id, byKey[KEY_DIRECTOR_MODEL])
        val effort = ModelCatalog.normalizeEffort(model, byKey[KEY_AGENT_EFFORT])
        val threshold = byKey[KEY_THRESHOLD_PERCENT]?.toIntOrNull()
            ?.coerceIn(MIN_THRESHOLD_PERCENT, MAX_THRESHOLD_PERCENT)
            ?: DEFAULT_THRESHOLD_PERCENT
        return AgentSettings(
            prompt = DEFAULT_AGENT_PROMPT,
            providerId = model.providerId,
            modelId = model.modelId,
            effort = effort,
            contextThresholdPercent = threshold,
        )
    }

    companion object {
        const val KEY_KIMI_API_KEY = "kimi_api_key_wrapped"
        const val KEY_OPENCODE_GO_API_KEY = "opencode_go_api_key_wrapped"
        const val KEY_DIRECTOR_PROVIDER = "director_provider"
        const val KEY_DIRECTOR_MODEL = "director_model"
        const val KEY_DIRECTOR_SESSION_ID = "director_session_id"
        const val KEY_DIRECTOR_AUTO_APPROVE = "director_auto_approve"
        const val KEY_DIRECTOR_TOKEN_BUDGET = "director_token_budget"
        const val KEY_PAIRING_RESET_FOR_HTTP = "pairing_reset_for_http"
        const val KEY_CHAT_WALLPAPER = "chat_wallpaper"
        const val KEY_APP_LOCK_ENABLED = "applock_enabled"
        const val KEY_CHILD_AGENT_EXECUTOR = ChildAgentExecutorPrefs.KEY
        const val KEY_CHILD_AGENT_EXECUTORS_LEGACY = ChildAgentExecutorPrefs.LEGACY_KEY

        /**
         * Legacy key for a user-edited Director prompt. It is never written and always ignored:
         * stale rows left in the database are harmless because the built-in prompt always wins.
         */
        const val KEY_AGENT_PROMPT = "agent_prompt"
        const val KEY_AGENT_EFFORT = "agent_effort"
        const val KEY_THRESHOLD_PERCENT = "context_threshold_percent"
        private const val MAX_API_KEY_LENGTH = 4096
    }
}

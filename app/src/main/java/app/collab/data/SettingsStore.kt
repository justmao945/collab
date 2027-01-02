package app.collab.data

import app.collab.db.SettingsDao
import app.collab.db.SettingEntity
import app.collab.model.AgentSettings
import app.collab.model.ChildAgentExecutorId
import app.collab.model.ChildAgentExecutorPrefs
import app.collab.model.ChildAgentTier
import app.collab.model.ChildTierModelOverride
import app.collab.model.ChildTierModelOverrides
import app.collab.model.DEFAULT_AGENT_PROMPT
import app.collab.model.DEFAULT_MAX_PARALLEL_TASKS
import app.collab.model.DEFAULT_RESOURCE_CACHE_MB
import app.collab.model.RESOURCE_CACHE_OPTIONS_MB
import app.collab.model.DEFAULT_THRESHOLD_PERCENT
import app.collab.model.MAX_MAX_PARALLEL_TASKS
import app.collab.model.MIN_MAX_PARALLEL_TASKS
import app.collab.model.MAX_THRESHOLD_PERCENT
import app.collab.model.MIN_THRESHOLD_PERCENT
import app.collab.model.WallpaperIds
import app.collab.net.NodeJson
import app.collab.provider.ModelCatalog
import app.collab.provider.ProviderCatalog
import app.collab.schedule.ScheduledAgentModelConfig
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

    /** Phone-local built-in tier model/effort overrides; absent tiers follow the Node config. */
    fun observeBuiltinTierModelOverrides(): Flow<Map<String, ChildTierModelOverride>> =
        observeSetting(ChildTierModelOverrides.KEY).map(ChildTierModelOverrides::decodeOverrides)

    suspend fun getBuiltinTierModelOverrides(): Map<String, ChildTierModelOverride> =
        ChildTierModelOverrides.decodeOverrides(dao.get(ChildTierModelOverrides.KEY))

    suspend fun getBuiltinTierModelOverride(tierId: String): ChildTierModelOverride? {
        val tier = ChildAgentTier.fromId(tierId) ?: return null
        return getBuiltinTierModelOverrides()[tier.id]
    }

    suspend fun saveBuiltinTierModelOverride(
        tierId: String,
        override: ChildTierModelOverride?,
    ) {
        val tier = ChildAgentTier.fromId(tierId)
            ?: throw IllegalArgumentException("Unsupported child agent tier: $tierId")
        val normalized = if (override == null) {
            null
        } else {
            val model = ModelCatalog.models.firstOrNull { it.modelId == override.modelId.trim() }
                ?: throw IllegalArgumentException("Unsupported model: ${override.modelId}")
            val effort = override.effort.trim()
            require(effort in model.efforts) { "Unsupported thinking effort: $effort" }
            ChildTierModelOverride(model.modelId, effort)
        }
        childAgentMutex.withLock {
            val next = getBuiltinTierModelOverrides().toMutableMap()
            if (normalized == null) next.remove(tier.id) else next[tier.id] = normalized
            dao.put(
                SettingEntity(
                    ChildTierModelOverrides.KEY,
                    ChildTierModelOverrides.encodeOverrides(next),
                ),
            )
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

    fun observeMaxParallelTasks(): Flow<Int> =
        observeSetting(KEY_MAX_PARALLEL_TASKS).map(::toMaxParallelTasks)

    suspend fun getMaxParallelTasks(): Int = toMaxParallelTasks(getSetting(KEY_MAX_PARALLEL_TASKS))

    suspend fun setMaxParallelTasks(value: Int) {
        childAgentMutex.withLock {
            dao.put(
                SettingEntity(
                    KEY_MAX_PARALLEL_TASKS,
                    value.coerceIn(MIN_MAX_PARALLEL_TASKS, MAX_MAX_PARALLEL_TASKS).toString(),
                ),
            )
        }
    }

    private fun toMaxParallelTasks(raw: String?): Int =
        raw?.trim()?.toIntOrNull()?.coerceIn(MIN_MAX_PARALLEL_TASKS, MAX_MAX_PARALLEL_TASKS)
            ?: DEFAULT_MAX_PARALLEL_TASKS

    fun observeResourceCacheLimitMb(): Flow<Int> =
        observeSetting(KEY_RESOURCE_CACHE_LIMIT_MB).map(::toResourceCacheLimitMb)

    suspend fun getResourceCacheLimitMb(): Int =
        toResourceCacheLimitMb(getSetting(KEY_RESOURCE_CACHE_LIMIT_MB))

    suspend fun setResourceCacheLimitMb(value: Int) {
        dao.put(SettingEntity(KEY_RESOURCE_CACHE_LIMIT_MB, toResourceCacheLimitMb(value.toString()).toString()))
    }

    private fun toResourceCacheLimitMb(raw: String?): Int {
        val requested = raw?.trim()?.toIntOrNull() ?: return DEFAULT_RESOURCE_CACHE_MB
        return RESOURCE_CACHE_OPTIONS_MB.minByOrNull { kotlin.math.abs(it - requested) }
            ?: DEFAULT_RESOURCE_CACHE_MB
    }

    fun observePairingResetNotice(): Flow<Boolean> = dao.observeAll().map { list ->
        list.any { it.key == KEY_PAIRING_RESET_FOR_HTTP && it.value == "1" }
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

    fun observeScheduledAgentModel(): Flow<ScheduledAgentModelConfig> =
        observeSetting(KEY_SCHEDULED_AGENT_MODEL).map(::decodeScheduledAgentModel)

    suspend fun getScheduledAgentModel(): ScheduledAgentModelConfig =
        decodeScheduledAgentModel(getSetting(KEY_SCHEDULED_AGENT_MODEL))

    suspend fun saveScheduledAgentModel(config: ScheduledAgentModelConfig) {
        val model = ModelCatalog.require(config.providerId, config.modelId)
        require(config.effort in model.efforts) { "Unsupported thinking effort: ${config.effort}" }
        val normalized = ScheduledAgentModelConfig(model.providerId, model.modelId, config.effort)
        putSetting(
            KEY_SCHEDULED_AGENT_MODEL,
            NodeJson.encodeToString(ScheduledAgentModelConfig.serializer(), normalized),
        )
    }

    private fun decodeScheduledAgentModel(raw: String?): ScheduledAgentModelConfig {
        if (raw.isNullOrBlank()) return ScheduledAgentModelConfig()
        return try {
            val stored = NodeJson.decodeFromString(ScheduledAgentModelConfig.serializer(), raw)
            val model = ModelCatalog.find(stored.providerId, stored.modelId)
            if (model == null) {
                ScheduledAgentModelConfig()
            } else if (stored.effort !in model.efforts) {
                ScheduledAgentModelConfig()
            } else {
                ScheduledAgentModelConfig(model.providerId, model.modelId, stored.effort)
            }
        } catch (_: Exception) {
            ScheduledAgentModelConfig()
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
        const val KEY_PAIRING_RESET_FOR_HTTP = "pairing_reset_for_http"
        const val KEY_CHAT_WALLPAPER = "chat_wallpaper"
        const val KEY_MAX_PARALLEL_TASKS = "max_parallel_child_tasks_v1"
        const val KEY_RESOURCE_CACHE_LIMIT_MB = "resource_cache_limit_mb_v1"
        const val KEY_CHILD_AGENT_EXECUTOR = ChildAgentExecutorPrefs.KEY
        const val KEY_CHILD_AGENT_EXECUTORS_LEGACY = ChildAgentExecutorPrefs.LEGACY_KEY
        const val KEY_BUILTIN_TIER_MODEL_OVERRIDES = ChildTierModelOverrides.KEY

        /**
         * Legacy key for a user-edited Director prompt. It is never written and always ignored:
         * stale rows left in the database are harmless because the built-in prompt always wins.
         */
        const val KEY_AGENT_PROMPT = "agent_prompt"
        const val KEY_AGENT_EFFORT = "agent_effort"
        const val KEY_THRESHOLD_PERCENT = "context_threshold_percent"
        const val KEY_SCHEDULED_AGENT_MODEL = "scheduled_agent_model_v1"
        private const val MAX_API_KEY_LENGTH = 4096
    }
}

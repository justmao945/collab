package app.collab.data

import app.collab.db.SettingsDao
import app.collab.db.SettingEntity
import app.collab.model.AgentSettings
import app.collab.model.DEFAULT_AGENT_PROMPT
import app.collab.model.DEFAULT_EFFORT
import app.collab.model.DEFAULT_THRESHOLD_PERCENT
import app.collab.model.MAX_THRESHOLD_PERCENT
import app.collab.model.MIN_THRESHOLD_PERCENT
import app.collab.model.THINKING_EFFORTS
import app.collab.storage.SecretBox
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

class SettingsStore(
    private val dao: SettingsDao,
    private val secretBox: SecretBox,
) {
    fun observeAgentSettings(): Flow<AgentSettings> = dao.observeAll().map(::toAgentSettings)

    fun observeKimiKeyPresent(): Flow<Boolean> = dao.observeAll().map { list ->
        list.any { it.key == KEY_KIMI_API_KEY && it.value.isNotBlank() }
    }

    fun observePairingResetNotice(): Flow<Boolean> = dao.observeAll().map { list ->
        list.any { it.key == KEY_PAIRING_RESET_FOR_HTTP && it.value == "1" }
    }

    suspend fun clearPairingResetNotice() {
        dao.delete(KEY_PAIRING_RESET_FOR_HTTP)
    }

    suspend fun getAgentSettings(): AgentSettings = toAgentSettings(dao.observeAll().first())

    suspend fun saveEffort(effort: String) {
        require(effort in THINKING_EFFORTS) { "Unsupported thinking effort: $effort" }
        dao.put(SettingEntity(KEY_AGENT_EFFORT, effort))
    }

    suspend fun saveThresholdPercent(percent: Int) {
        val clamped = percent.coerceIn(MIN_THRESHOLD_PERCENT, MAX_THRESHOLD_PERCENT)
        dao.put(SettingEntity(KEY_THRESHOLD_PERCENT, clamped.toString()))
    }

    suspend fun saveAgentSettings(settings: AgentSettings) {
        // The Director prompt is always the built-in DEFAULT_AGENT_PROMPT, so only effort and the
        // context threshold are persisted. No agent_prompt row is ever written.
        saveEffort(settings.effort)
        saveThresholdPercent(settings.contextThresholdPercent)
    }

    suspend fun hasApiKey(): Boolean =
        dao.get(KEY_KIMI_API_KEY)?.isNotBlank() == true

    suspend fun saveApiKey(rawKey: String) {
        val key = rawKey.trim()
        if (key.isEmpty()) {
            clearApiKey()
            return
        }
        require(key.length <= MAX_API_KEY_LENGTH) { "API key is too long" }
        require(!key.contains('\n') && !key.contains('\r')) { "API key must be a single line" }
        dao.put(SettingEntity(KEY_KIMI_API_KEY, secretBox.wrap(key)))
    }

    suspend fun readApiKey(): String? {
        val wrapped = dao.get(KEY_KIMI_API_KEY)?.takeIf { it.isNotBlank() } ?: return null
        return secretBox.unwrapOrNull(wrapped)?.takeIf { it.isNotBlank() }
    }

    suspend fun clearApiKey() {
        dao.delete(KEY_KIMI_API_KEY)
    }

    private fun toAgentSettings(settings: List<SettingEntity>): AgentSettings {
        val byKey = settings.associate { it.key to it.value }
        val effort = byKey[KEY_AGENT_EFFORT]?.takeIf { it in THINKING_EFFORTS } ?: DEFAULT_EFFORT
        val threshold = byKey[KEY_THRESHOLD_PERCENT]?.toIntOrNull()
            ?.coerceIn(MIN_THRESHOLD_PERCENT, MAX_THRESHOLD_PERCENT)
            ?: DEFAULT_THRESHOLD_PERCENT
        val prompt = DEFAULT_AGENT_PROMPT
        return AgentSettings(prompt = prompt, effort = effort, contextThresholdPercent = threshold)
    }

    companion object {
        const val KEY_KIMI_API_KEY = "kimi_api_key_wrapped"
        const val KEY_PAIRING_RESET_FOR_HTTP = "pairing_reset_for_http"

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

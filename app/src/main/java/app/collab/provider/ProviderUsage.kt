package app.collab.provider

import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull

/** Provider usage/quota request or payload failure. Messages never include API keys. */
class ProviderUsageException(message: String, val status: Int? = null) : Exception(message)

data class ProviderUsageLimit(
    val id: String,
    val status: String,
    val percent: Double,
    val resetsAt: String? = null,
) {
    val rateLimited: Boolean get() = status == "rate-limited"
}

data class ProviderUsage(val limits: List<ProviderUsageLimit>)

/**
 * Strict parsers for the fixed provider account usage endpoints. Shapes mirror Craft's actual
 * provider contracts: OpenCode Go reports 5-hour/weekly/monthly percent windows; Kimi Code reports
 * optional used-ratio windows with ISO reset times.
 */
object ProviderUsageParser {
    const val ROLLING = "rolling"
    const val WEEKLY = "weekly"
    const val MONTHLY = "monthly"

    private const val STATUS_OK = "ok"
    private const val STATUS_RATE_LIMITED = "rate-limited"
    private val OPENCODE_LIMIT_IDS = listOf(ROLLING, WEEKLY, MONTHLY)
    private val KIMI_LIMIT_KEYS = listOf(
        "limit_5h" to ROLLING,
        "limit_7d" to WEEKLY,
        "limit_month_total" to MONTHLY,
    )
    private val ISO_TIMESTAMP =
        Regex("""^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}(?:\.\d+)?(?:Z|[+-]\d{2}:\d{2})$""")
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    fun parse(providerId: String, raw: String): ProviderUsage {
        val element = try {
            json.parseToJsonElement(raw)
        } catch (_: Exception) {
            throw invalidUsage()
        }
        return parse(providerId, element)
    }

    fun parse(providerId: String, element: JsonElement): ProviderUsage {
        val root = element as? JsonObject ?: throw invalidUsage()
        return when (providerId) {
            ProviderCatalog.OPENCODE_GO -> parseOpenCode(root)
            ProviderCatalog.KIMI_CODE -> parseKimi(root)
            else -> throw ProviderUsageException(
                "${ProviderCatalog.require(providerId).name} does not report usage limits",
            )
        }
    }

    private fun parseOpenCode(root: JsonObject): ProviderUsage {
        val usage = root["usage"] as? JsonObject ?: throw invalidUsage()
        val limits = OPENCODE_LIMIT_IDS.map { id ->
            val entry = usage[id] as? JsonObject ?: throw invalidUsage()
            val statusPrimitive = entry["status"] as? JsonPrimitive
            val status = statusPrimitive
                ?.takeIf { it.isString && (it.content == STATUS_OK || it.content == STATUS_RATE_LIMITED) }
                ?.content
                ?: throw invalidUsage()
            val percent = entry.numberValue("percent") ?: throw invalidUsage()
            if (!percent.isFinite() || percent < 0.0 || percent > 100.0) throw invalidUsage()
            val resetsAt = (entry["resetsAt"] as? JsonPrimitive)
                ?.takeIf { it.isString }
                ?.content
                ?: throw invalidUsage()
            ProviderUsageLimit(id = id, status = status, percent = percent, resetsAt = resetsAt)
        }
        return ProviderUsage(limits)
    }

    private fun parseKimi(root: JsonObject): ProviderUsage {
        val usages = root["usages"] as? JsonObject ?: throw invalidUsage()
        val limits = mutableListOf<ProviderUsageLimit>()
        for ((key, id) in KIMI_LIMIT_KEYS) {
            val element = usages[key] ?: continue
            if (element is JsonNull) continue
            val entry = element as? JsonObject ?: throw invalidUsage()
            val ratio = ratioValue(entry["used_ratio"] ?: throw invalidUsage()) ?: throw invalidUsage()
            if (!ratio.isFinite() || ratio < 0.0 || ratio > 1.0) throw invalidUsage()
            val resetsAt = when (val reset = entry["reset_time"]) {
                null, is JsonNull -> null
                is JsonPrimitive -> {
                    if (!reset.isString) throw invalidUsage()
                    val trimmed = reset.content.trim()
                    if (!isIsoTimestamp(trimmed)) throw invalidUsage()
                    trimmed
                }
                else -> throw invalidUsage()
            }
            limits += ProviderUsageLimit(
                id = id,
                status = if (ratio >= 1.0) STATUS_RATE_LIMITED else STATUS_OK,
                percent = Math.round(ratio * 10000.0) / 100.0,
                resetsAt = resetsAt,
            )
        }
        return ProviderUsage(limits)
    }

    private fun JsonObject.numberValue(key: String): Double? {
        val primitive = this[key] as? JsonPrimitive ?: return null
        if (primitive.isString) return null
        return primitive.doubleOrNull
    }

    private fun ratioValue(element: JsonElement): Double? {
        val primitive = element as? JsonPrimitive ?: return null
        if (primitive.isString) {
            val trimmed = primitive.content.trim()
            if (trimmed.isEmpty()) return null
            return trimmed.toDoubleOrNull()
        }
        return primitive.doubleOrNull
    }

    private fun isIsoTimestamp(value: String): Boolean {
        if (!ISO_TIMESTAMP.matches(value)) return false
        return runCatching { OffsetDateTime.parse(value) }.isSuccess ||
            runCatching { Instant.parse(value) }.isSuccess
    }

    private fun invalidUsage(): ProviderUsageException =
        ProviderUsageException("The provider returned invalid usage limits")
}

object ProviderUsageFormat {
    /** A window is limited when the provider says so or utilization reached 100%. */
    fun isLimited(rateLimited: Boolean, percent: Double?): Boolean =
        rateLimited || (percent != null && percent >= 100.0)

    /** Formats an ISO reset timestamp for display; an unparseable value is returned verbatim. */
    fun resetTime(
        value: String,
        locale: Locale = Locale.getDefault(),
        zone: ZoneId = ZoneId.systemDefault(),
    ): String {
        val instant = runCatching { OffsetDateTime.parse(value).toInstant() }
            .recoverCatching { Instant.parse(value) }
            .getOrNull()
            ?: return value
        val pattern = if (locale.language.lowercase().startsWith("zh")) "M/d HH:mm" else "M/d, h:mm a"
        return DateTimeFormatter.ofPattern(pattern, locale)
            .withZone(zone)
            .format(instant)
    }
}

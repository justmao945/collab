package app.collab.model

import java.util.Locale

/**
 * Pure Craft-compatible formatting for real Worker metrics. Missing or non-measurable values stay
 * "—" instead of fabricated estimates; no LiveOutputRate estimate is synthesized here.
 */
object WorkerMetrics {
    const val UNAVAILABLE = "—"
    private val LOCALE = Locale.US

    fun contextText(usage: WorkerUsage, contextWindow: Int): String {
        val used = usage.context ?: return UNAVAILABLE
        if (used <= 0) return UNAVAILABLE
        val usedText = formatTokens(used.toDouble())
        if (contextWindow <= 0) return usedText
        val percent = Math.round(used.toDouble() / contextWindow * 1000.0) / 10.0
        return "$usedText / ${formatTokens(contextWindow.toDouble())} · " +
            String.format(LOCALE, "%.1f", percent) + "%"
    }

    fun speedText(usage: WorkerUsage): String = formatRate(usage.outputRate)

    fun tokensText(usage: WorkerUsage): String =
        if (usage.requests > 0) {
            "${formatTokens(usage.input.toDouble())} / ${formatTokens(usage.output.toDouble())}"
        } else {
            UNAVAILABLE
        }

    fun cacheHitText(usage: WorkerUsage): String =
        if (usage.requests > 0 && usage.input > 0) "${Math.round(usage.cacheRate)}%" else UNAVAILABLE

    fun requestsText(usage: WorkerUsage): String =
        if (usage.requests > 0) usage.requests.toString() else UNAVAILABLE

    fun elapsedText(startedAt: Long, finishedAt: Long, running: Boolean, now: Long): String {
        if (startedAt <= 0L) return UNAVAILABLE
        val end = when {
            running -> now
            finishedAt > 0L -> finishedAt
            else -> return UNAVAILABLE
        }
        return formatElapsed(maxOf(0L, end - startedAt))
    }

    fun formatRate(rate: Double?): String {
        if (rate == null || !rate.isFinite() || rate <= 0.0) return UNAVAILABLE
        val value = when {
            rate >= 1000.0 -> String.format(LOCALE, "%.1fk", rate / 1000.0)
            rate >= 100.0 -> Math.round(rate).toString()
            else -> String.format(LOCALE, "%.1f", rate)
        }
        return "$value tok/s"
    }

    fun formatTokens(count: Double): String {
        if (!count.isFinite() || count <= 0.0) return "0"
        return when {
            count >= 1_000_000.0 -> {
                val scaled = count / 1_000_000.0
                val decimals = if (count >= 10_000_000.0) 0 else 1
                String.format(LOCALE, "%.${decimals}f", scaled) + "M"
            }
            count >= 1_000.0 -> {
                val scaled = count / 1_000.0
                val decimals = if (count >= 100_000.0) 0 else 1
                String.format(LOCALE, "%.${decimals}f", scaled) + "k"
            }
            else -> Math.round(count).toString()
        }
    }

    fun formatElapsed(elapsedMs: Long): String {
        val seconds = maxOf(0L, elapsedMs / 1000L)
        val hours = seconds / 3600L
        val minutes = (seconds % 3600L) / 60L
        val rest = seconds % 60L
        return if (hours > 0L) {
            String.format(LOCALE, "%d:%02d:%02d", hours, minutes, rest)
        } else {
            String.format(LOCALE, "%02d:%02d", minutes, rest)
        }
    }
}

/**
 * Pure Worker display matching against the Node's synced caches. Snapshot fields always win; the
 * remote Node model catalog is only a fallback for blank snapshot fields, and Director models are
 * never consulted.
 */
object WorkerDisplay {
    fun projectName(worker: WorkerSnapshot, projects: List<ProjectInfo>): String? =
        projects.firstOrNull { it.id == worker.projectId }?.name?.takeIf { it.isNotBlank() }

    fun profileName(worker: WorkerSnapshot, profiles: List<ChildProfile>): String? =
        profiles.firstOrNull { it.id == worker.profileId }?.name?.takeIf { it.isNotBlank() }

    fun modelEffortText(
        worker: WorkerSnapshot,
        models: List<ModelInfo>,
        defaultEffortLabel: String,
    ): String {
        val catalog = models.firstOrNull { it.alias == worker.modelAlias }
        val displayName = worker.modelName.takeIf { it.isNotBlank() }
            ?: catalog?.name?.takeIf { it.isNotBlank() }
            ?: worker.modelAlias.ifBlank { WorkerMetrics.UNAVAILABLE }
        val effectiveEffort = worker.effort.takeIf { it.isNotBlank() }
            ?: catalog?.defaultEffort?.takeIf { it.isNotBlank() }
            ?: defaultEffortLabel
        return "$displayName · $effectiveEffort"
    }
}

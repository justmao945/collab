package app.collab.model

import java.util.Locale

/** Pure formatting for real WorkerSummary metrics; unavailable/null values stay "—". */
object WorkerMetrics {
    const val UNAVAILABLE = "—"
    private val LOCALE = Locale.US

    fun contextText(usage: WorkerUsage): String {
        val used = usage.contextTokens ?: return UNAVAILABLE
        if (used <= 0) return UNAVAILABLE
        val usedText = formatTokens(used.toDouble())
        val window = usage.contextWindow ?: return usedText
        if (window <= 0) return usedText
        val percent = Math.round(used.toDouble() / window * 1000.0) / 10.0
        return "$usedText / ${formatTokens(window.toDouble())} · " +
            String.format(LOCALE, "%.1f", percent) + "%"
    }

    fun speedText(usage: WorkerUsage): String = formatRate(usage.outputTokensPerSecond)

    fun tokensText(usage: WorkerUsage): String {
        val input = usage.inputTokens ?: return UNAVAILABLE
        val output = usage.outputTokens ?: return UNAVAILABLE
        return "${formatTokens(input.toDouble())} / ${formatTokens(output.toDouble())}"
    }

    fun cacheHitText(usage: WorkerUsage): String {
        val input = usage.inputTokens ?: return UNAVAILABLE
        val cached = usage.cachedInputTokens ?: return UNAVAILABLE
        if (input <= 0) return UNAVAILABLE
        return "${Math.round(cached.toDouble() / input * 100.0)}%"
    }

    fun requestsText(usage: WorkerUsage): String =
        usage.requests?.toString() ?: UNAVAILABLE

    fun elapsedText(elapsedMs: Long): String =
        if (elapsedMs <= 0L) UNAVAILABLE else formatElapsed(elapsedMs)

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

/** Worker display uses only frozen fields carried by WorkerSummary; never fabricates fallbacks. */
object WorkerDisplay {
    /** Primary card line: task title when present, otherwise the profile name. */
    fun title(worker: WorkerSummary): String =
        worker.title.trim().takeIf { it.isNotEmpty() }
            ?: worker.name.ifBlank { worker.id }

    /** Secondary card line: profile name followed by model, e.g. "Small Worker · DeepSeek V4.1 Flash". */
    fun cardMeta(worker: WorkerSummary): String {
        val profile = worker.name.trim().takeIf { it.isNotEmpty() }
            ?: worker.profileName.trim()
        val model = worker.modelName.trim()
        return listOfNotNull(
            profile.takeIf { it.isNotEmpty() },
            model.takeIf { it.isNotEmpty() },
        ).joinToString(" · ")
    }

    fun projectName(worker: WorkerSummary): String =
        worker.projectName.ifBlank { worker.projectId.ifBlank { WorkerMetrics.UNAVAILABLE } }

    fun profileName(worker: WorkerSummary): String =
        worker.profileName.ifBlank { worker.profileId.ifBlank { WorkerMetrics.UNAVAILABLE } }

    fun modelEffortText(worker: WorkerSummary, defaultEffortLabel: String): String {
        val displayName = worker.modelName.takeIf { it.isNotBlank() }
            ?: worker.modelAlias.takeIf { it.isNotBlank() }
            ?: WorkerMetrics.UNAVAILABLE
        val effectiveEffort = worker.effort.takeIf { it.isNotBlank() } ?: defaultEffortLabel
        return "$displayName · $effectiveEffort"
    }
}

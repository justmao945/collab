package app.collab.model

import org.junit.Assert.assertEquals
import org.junit.Test

class WorkerMetricsTest {
    private fun worker(
        projectId: String = "proj",
        projectName: String = "Collab App",
        profileId: String = "prof",
        profileName: String = "Builder",
        modelAlias: String = "alias",
        modelName: String = "Model",
        effort: String = "high",
    ) = WorkerSummary(
        id = "w1",
        projectId = projectId,
        projectName = projectName,
        profileId = profileId,
        profileName = profileName,
        modelAlias = modelAlias,
        modelName = modelName,
        effort = effort,
    )

    @Test
    fun contextUsesRealTokensAndNullableWindow() {
        val usage = WorkerUsage(contextTokens = 12_345, contextWindow = 1_048_576)
        assertEquals("12.3k / 1.0M · 1.2%", WorkerMetrics.contextText(usage))
        assertEquals("12.3k / 1.0M · 1.2%", WorkerMetrics.contextText(usage.copy(contextWindow = 1_000_000)))
        assertEquals("12.3k", WorkerMetrics.contextText(usage.copy(contextWindow = null)))
        assertEquals("12.3k", WorkerMetrics.contextText(usage.copy(contextWindow = 0)))
        assertEquals("—", WorkerMetrics.contextText(WorkerUsage(contextTokens = null)))
        assertEquals("—", WorkerMetrics.contextText(WorkerUsage(contextTokens = 0)))
    }

    @Test
    fun tokenAndRateFormattingMatchBoundaries() {
        assertEquals("999", WorkerMetrics.formatTokens(999.0))
        assertEquals("1.0k", WorkerMetrics.formatTokens(1_000.0))
        assertEquals("15.2k", WorkerMetrics.formatTokens(15_200.0))
        assertEquals("100k", WorkerMetrics.formatTokens(100_000.0))
        assertEquals("1.0M", WorkerMetrics.formatTokens(1_000_000.0))
        assertEquals("10M", WorkerMetrics.formatTokens(10_000_000.0))
        assertEquals("—", WorkerMetrics.formatRate(null))
        assertEquals("—", WorkerMetrics.formatRate(0.0))
        assertEquals("—", WorkerMetrics.formatRate(Double.NaN))
        assertEquals("—", WorkerMetrics.formatRate(-1.0))
        assertEquals("26.7 tok/s", WorkerMetrics.formatRate(26.666))
        assertEquals("100 tok/s", WorkerMetrics.formatRate(100.4))
        assertEquals("1.0k tok/s", WorkerMetrics.formatRate(1000.0))
    }

    @Test
    fun omittedUsageStaysUnavailableAndReturnedUsageIsRendered() {
        val omitted = WorkerUsage()
        assertEquals("—", WorkerMetrics.speedText(omitted))
        assertEquals("—", WorkerMetrics.tokensText(omitted))
        assertEquals("—", WorkerMetrics.cacheHitText(omitted))
        assertEquals("—", WorkerMetrics.requestsText(omitted))
        val usage = WorkerUsage(
            contextTokens = 5_000,
            contextWindow = 100_000,
            inputTokens = 1_200,
            outputTokens = 345,
            cachedInputTokens = 600,
            requests = 2,
            outputTokensPerSecond = 20.5,
        )
        assertEquals("20.5 tok/s", WorkerMetrics.speedText(usage))
        assertEquals("1.2k / 345", WorkerMetrics.tokensText(usage))
        assertEquals("50%", WorkerMetrics.cacheHitText(usage))
        assertEquals("2", WorkerMetrics.requestsText(usage))
    }

    @Test
    fun elapsedUsesNodeElapsedMsAndNeverFabricatesMissingDuration() {
        assertEquals("—", WorkerMetrics.elapsedText(0))
        assertEquals("—", WorkerMetrics.elapsedText(-5))
        assertEquals("00:04", WorkerMetrics.elapsedText(4_000))
        assertEquals("1:02:05", WorkerMetrics.formatElapsed(3_725_000))
        assertEquals("00:00", WorkerMetrics.formatElapsed(-5))
    }

    @Test
    fun workerDisplayUsesFrozenSummaryNamesOnly() {
        val target = worker()
        assertEquals("Collab App", WorkerDisplay.projectName(target))
        assertEquals("Builder", WorkerDisplay.profileName(target))
        assertEquals("proj", WorkerDisplay.projectName(target.copy(projectName = "")))
        assertEquals("prof", WorkerDisplay.profileName(target.copy(profileName = "")))
        assertEquals("—", WorkerDisplay.projectName(target.copy(projectId = "", projectName = "")))
        assertEquals("—", WorkerDisplay.profileName(target.copy(profileId = "", profileName = "")))
    }

    @Test
    fun workerModelDisplayUsesSummaryNameThenAliasThenDefaultEffort() {
        assertEquals("Snapshot Name · low", WorkerDisplay.modelEffortText(
            worker(modelName = "Snapshot Name", effort = "low"),
            "default",
        ))
        assertEquals("alias · low", WorkerDisplay.modelEffortText(
            worker(modelName = "", effort = "low"),
            "default",
        ))
        assertEquals("alias · default", WorkerDisplay.modelEffortText(
            worker(modelName = "", effort = ""),
            "default",
        ))
        assertEquals("— · default", WorkerDisplay.modelEffortText(
            worker(modelAlias = "", modelName = "", effort = ""),
            "default",
        ))
    }
}

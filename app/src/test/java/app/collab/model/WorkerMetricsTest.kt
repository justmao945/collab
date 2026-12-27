package app.collab.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class WorkerMetricsTest {
    private fun worker(
        projectId: String = "proj",
        profileId: String = "prof",
        modelAlias: String = "alias",
        modelName: String = "Model",
        effort: String = "high",
    ) = WorkerSnapshot(
        id = "w1",
        projectId = projectId,
        profileId = profileId,
        modelAlias = modelAlias,
        modelName = modelName,
        effort = effort,
    )

    @Test
    fun contextMatchesCraftUsedWindowPercentFormat() {
        val usage = WorkerUsage(context = 12_345)
        assertEquals("12.3k / 1.0M · 1.2%", WorkerMetrics.contextText(usage, 1_048_576))
        assertEquals("12.3k / 1.0M · 1.2%", WorkerMetrics.contextText(usage, 1_000_000))
        assertEquals("12.3k", WorkerMetrics.contextText(usage, 0))
        assertEquals("—", WorkerMetrics.contextText(WorkerUsage(context = null), 1_000_000))
        assertEquals("—", WorkerMetrics.contextText(WorkerUsage(context = 0), 1_000_000))
    }

    @Test
    fun tokenAndRateFormattingMatchCraftBoundaries() {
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
    fun speedTokensCacheAndRequestsStayUnavailableWhenProviderOmitsUsage() {
        val omitted = WorkerUsage()
        assertEquals("—", WorkerMetrics.speedText(omitted))
        assertEquals("—", WorkerMetrics.tokensText(omitted))
        assertEquals("—", WorkerMetrics.cacheHitText(omitted))
        assertEquals("—", WorkerMetrics.requestsText(omitted))

        val usage = WorkerUsage(
            input = 1_200,
            output = 345,
            cache = 600,
            cacheRate = 50.0,
            requests = 2,
            outputRate = 20.5,
        )
        assertEquals("20.5 tok/s", WorkerMetrics.speedText(usage))
        assertEquals("1.2k / 345", WorkerMetrics.tokensText(usage))
        assertEquals("50%", WorkerMetrics.cacheHitText(usage))
        assertEquals("2", WorkerMetrics.requestsText(usage))
    }

    @Test
    fun elapsedUsesRealRunTimingAndUnavailableWithoutStart() {
        assertEquals("—", WorkerMetrics.elapsedText(0, 0, running = true, now = 5000))
        assertEquals("—", WorkerMetrics.elapsedText(1000, 0, running = false, now = 5000))
        assertEquals("00:04", WorkerMetrics.elapsedText(1000, 0, running = true, now = 5000))
        assertEquals("00:04", WorkerMetrics.elapsedText(1000, 5000, running = false, now = 0))
        assertEquals("1:02:05", WorkerMetrics.formatElapsed(3_725_000))
        assertEquals("00:00", WorkerMetrics.formatElapsed(-5))
    }

    @Test
    fun workerDisplayMatchesRemoteIdsIncludingArchivedProfiles() {
        val projects = listOf(
            ProjectInfo(id = "other", name = "Other"),
            ProjectInfo(id = "proj", name = "Collab App"),
        )
        val profiles = listOf(
            ChildProfile(id = "prof", name = "Archived Builder", archived = true),
            ChildProfile(id = "active", name = "Active"),
        )
        val target = worker(projectId = "proj", profileId = "prof")
        assertEquals("Collab App", WorkerDisplay.projectName(target, projects))
        assertEquals("Archived Builder", WorkerDisplay.profileName(target, profiles))
        assertNull(WorkerDisplay.projectName(target.copy(projectId = "missing"), projects))
        assertNull(WorkerDisplay.profileName(target.copy(profileId = "missing"), profiles))
    }

    @Test
    fun workerModelDisplayHonorsSnapshotAndNeverSubstitutesDirectorModel() {
        val models = listOf(
            ModelInfo(
                alias = "alias",
                name = "Cached Model Name",
                provider = "kimi-code",
                modelId = "k3.1-pro",
                efforts = listOf("low", "high"),
                defaultEffort = "high",
            ),
        )
        // Snapshot name/effort win even when the cached remote model differs (e.g. renamed or missing).
        assertEquals(
            "Snapshot Name · low",
            WorkerDisplay.modelEffortText(
                worker(modelName = "Snapshot Name", effort = "low"),
                models,
                "default",
            ),
        )
        assertEquals(
            "Snapshot Name · low",
            WorkerDisplay.modelEffortText(
                worker(modelName = "Snapshot Name", effort = "low"),
                emptyList(),
                "default",
            ),
        )
        // Missing snapshot fields fall back to the remote Node model cache, then the alias/default.
        assertEquals(
            "Cached Model Name · high",
            WorkerDisplay.modelEffortText(
                worker(modelName = "", effort = ""),
                models,
                "default",
            ),
        )
        assertEquals(
            "alias · default",
            WorkerDisplay.modelEffortText(
                worker(modelName = "", effort = ""),
                emptyList(),
                "default",
            ),
        )
        assertEquals(
            "— · default",
            WorkerDisplay.modelEffortText(
                worker(modelAlias = "", modelName = "", effort = ""),
                emptyList(),
                "default",
            ),
        )
    }
}

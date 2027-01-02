package app.collab

import android.graphics.Bitmap
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.collab.model.ResourceItem
import app.collab.model.WorkerCounts
import app.collab.model.WorkerSummary
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ResourcesUiTest {
    @get:Rule
    val composeRule = createEmptyComposeRule()

    private var scenario: ActivityScenario<MainActivity>? = null

    @After
    fun tearDown() {
        runCatching { scenario?.close() }
        scenario = null
        runCatching { runBlocking { CollabTestSupport.app().container.closeForTests() } }
    }

    @Test
    fun resourcesHubFiltersImageWebTextViewersAndPdfDownloadSave() {
        val fixture = seedFixture()
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val launched = launchLoaded(fixture.gateway)
        val vm = viewModel(launched)

        launched.onActivity { vm.navigate(AppRoute.Tasks) }
        composeRule.onNodeWithTag("tasks_open_resources").assertIsDisplayed()
        assertTrue(fixture.imageBytes.isNotEmpty())
        composeRule.onNodeWithTag("tasks_open_resources").performClick()
        waitForTag("resources_screen")
        waitForTag("resource_row_img1")
        RedesignScreens.capture("resources_hub_all_items")

        composeRule.onNodeWithTag("resource_filter_images").performClick()
        waitForTag("resource_tile_img1")
        composeRule.onNodeWithTag("resource_tile_img1").performClick()
        waitForTag("resource_image_viewer")
        composeRule.onNodeWithTag("resource_image_save_gallery").performClick()
        composeRule.waitUntil(15_000) {
            composeRule.onAllNodesWithText(context.getString(R.string.resource_saved_gallery))
                .fetchSemanticsNodes().isNotEmpty()
        }
        RedesignScreens.capture("resource_image_viewer_full")
        composeRule.onNodeWithTag("resource_viewer_close").performClick()
        waitForTag("resources_screen")

        composeRule.onNodeWithTag("resource_filter_web").performClick()
        waitForTag("resource_row_web1")
        composeRule.onNodeWithTag("resource_row_web1").performClick()
        waitForTag("resource_web_screen")
        composeRule.waitForIdle()
        Thread.sleep(1200)
        RedesignScreens.capture("resource_web_sandbox_preview")
        composeRule.onNodeWithTag("resource_web_js_toggle").performClick()
        composeRule.onNodeWithTag("resource_web_js_confirm").assertIsDisplayed().performClick()
        composeRule.onNodeWithText(context.getString(R.string.resource_js_on)).assertIsDisplayed()
        launched.onActivity { assertTrue(vm.back()) }
        waitForTag("resources_screen")

        composeRule.onNodeWithTag("resource_filter_all").performClick()
        composeRule.onNodeWithTag("resource_row_txt1").performScrollTo().performClick()
        waitForTag("resource_text_screen")
        composeRule.onNodeWithTag("resource_text_content", useUnmergedTree = true)
            .assertTextContains("deliverable notes line", substring = true)
        launched.onActivity { assertTrue(vm.back()) }
        waitForTag("resources_screen")

        composeRule.onNodeWithTag("resource_filter_docs").performClick()
        composeRule.onNodeWithTag("resource_row_pdf1").performScrollTo().performClick()
        composeRule.onNodeWithTag("resource_action_save_downloads").performClick()
        composeRule.waitUntil(15_000) {
            composeRule.onAllNodesWithText(context.getString(R.string.resource_saved_downloads))
                .fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithText(context.getString(R.string.action_cancel)).performClick()
        RedesignScreens.capture("resources_hub_docs_filter")
    }

    @Test
    fun workerBadgeAndDetailSectionNavigateToWorkerFilteredResources() {
        val fixture = seedFixture()
        val launched = launchLoaded(fixture.gateway)
        val vm = viewModel(launched)

        launched.onActivity { vm.navigate(AppRoute.Tasks) }
        composeRule.waitUntil(20_000) {
            composeRule.onAllNodesWithTag("worker_card_resources_w-res", useUnmergedTree = true)
                .fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag("worker_card_resources_w-res", useUnmergedTree = true)
            .assertTextContains("5", substring = true)
        RedesignScreens.capture("tasks_card_resource_count_badge")
        composeRule.onNodeWithTag("worker_card_open_w-res").performScrollTo().performClick()
        waitForTag("worker_detail_screen")
        composeRule.onNodeWithTag("worker_resources_view_all").performScrollTo().assertIsDisplayed()
        RedesignScreens.capture("worker_detail_deliverables_card")
        composeRule.onNodeWithTag("worker_resources_view_all").performClick()
        waitForTag("resources_screen")
        assertEquals(app.collab.Resources(workerId = "w-res", nodeId = CollabTestSupport.TEST_NODE_ID), vm.uiState.value.route)
        composeRule.waitUntil(10_000) {
            composeRule.onAllNodesWithTag("resource_row_img1").fetchSemanticsNodes().isNotEmpty()
        }
    }

    @Test
    fun cacheSettingsLimitPersistsAndClearEmptiesCache() {
        val fixture = seedFixture()
        val launched = launchLoaded(fixture.gateway)
        val vm = viewModel(launched)
        val repo = vm.container.resourceRepository!!
        runBlocking { repo.localFile(fixture.imageItem) }
        assertTrue(repo.cacheSizeBytes() > 0)

        launched.onActivity { vm.navigate(AppRoute.Settings) }
        composeRule.onNodeWithTag("settings_resource_cache").performScrollTo().performClick()
        waitForTag("resource_cache_screen")
        composeRule.onNodeWithTag("resource_cache_limit_256").performClick()
        CollabTestSupport.waitFor("cache limit 256 persisted") {
            runBlocking { vm.container.stores!!.settings.getResourceCacheLimitMb() } == 256
        }
        composeRule.onNodeWithTag("resource_cache_limit_512").performClick()
        CollabTestSupport.waitFor("cache limit 512 restored") {
            runBlocking { vm.container.stores!!.settings.getResourceCacheLimitMb() } == 512
        }
        composeRule.onNodeWithTag("resource_cache_clear").performClick()
        waitForTag("resource_cache_cleared_notice")
        assertEquals(0L, repo.cacheSizeBytes())
        RedesignScreens.capture("resource_cache_settings_screen")
    }

    private fun seedFixture(): Fixture {
        val bitmap = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888).apply { eraseColor(0xFF2D9C8A.toInt()) }
        val stream = ByteArrayOutputStream()
        bitmap.compress(Bitmap.CompressFormat.PNG, 100, stream)
        val pngBytes = stream.toByteArray()
        val sha = MessageDigest.getInstance("SHA-256").digest(pngBytes).joinToString("") { "%02x".format(it) }
        val image = ResourceItem(
            id = "img1",
            workerId = "w-res",
            workerTitle = "Generate Sprout icon preview",
            projectId = "proj",
            projectName = "Sprout",
            nodeId = CollabTestSupport.TEST_NODE_ID,
            name = "sprout-icon.png",
            relPath = "sprout-icon.png",
            kind = "image",
            mime = "image/png",
            sizeBytes = pngBytes.size.toLong(),
            sha256 = sha,
            modifiedAt = 1700000005000L,
        )
        val html = ("<!DOCTYPE html><html><head><link rel=\"stylesheet\" href=\"style.css\"></head>" +
            "<body><h1>Deliverable Report</h1><p>Sandbox preview with relative CSS</p></body></html>").toByteArray()
        val web = image.copy(
            id = "web1",
            name = "report.html",
            relPath = "report.html",
            kind = "web",
            mime = "text/html; charset=utf-8",
            sizeBytes = html.size.toLong(),
            sha256 = "",
            modifiedAt = 1700000004000L,
        )
        val txtBytes = "deliverable notes line\n".toByteArray()
        val txt = image.copy(
            id = "txt1",
            name = "notes.txt",
            relPath = "notes.txt",
            kind = "text",
            mime = "text/plain",
            sizeBytes = txtBytes.size.toLong(),
            sha256 = "",
            modifiedAt = 1700000003000L,
        )
        val pdfBytes = "%PDF-1.4 test".toByteArray()
        val pdf = image.copy(
            id = "pdf1",
            name = "summary.pdf",
            relPath = "summary.pdf",
            kind = "pdf",
            mime = "application/pdf",
            sizeBytes = pdfBytes.size.toLong(),
            sha256 = "",
            modifiedAt = 1700000002000L,
        )
        val worker = WorkerSummary(
            id = "w-res",
            name = "Good Worker",
            title = "Generate Sprout icon preview",
            projectId = "proj",
            projectName = "Sprout",
            tier = "good",
            status = "idle",
            createdAt = 1700000000000L,
            updatedAt = 1700000005000L,
            finishedAt = 1700000005000L,
            counts = WorkerCounts(changedFiles = 1, testEvidence = 0, resourceCount = 5),
        )
        val gateway = FakeUiNodeGateway().apply {
            workers = listOf(worker)
            resources = listOf(image, web, txt, pdf)
            resourceFiles = mapOf(
                "img1" to pngBytes,
                "web1" to html,
                "txt1" to txtBytes,
                "pdf1" to pdfBytes,
            )
            resourceSubfiles = mapOf(
                ("web1" to "style.css") to "body{background:#152028;color:#7ef0c8;font-family:sans-serif;padding:24px;}h1{color:#4ade80;}".toByteArray(),
            )
        }
        return Fixture(gateway, pngBytes, image)
    }

    private data class Fixture(
        val gateway: FakeUiNodeGateway,
        val imageBytes: ByteArray,
        val imageItem: ResourceItem,
    )

    private fun launchLoaded(gateway: FakeUiNodeGateway): ActivityScenario<MainActivity> {
        val app = CollabTestSupport.app()
        runBlocking {
            assertTrue(app.container.resetForTests(gateway, FakeUiKimiGateway()))
            app.container.stores!!.cache.savePaired(CollabTestSupport.pairedNode())
        }
        val launched = ActivityScenario.launch(MainActivity::class.java)
        scenario = launched
        lateinit var vm: CollabViewModel
        launched.onActivity { activity ->
            activity.window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
            vm = ViewModelProvider(activity)[CollabViewModel::class.java]
        }
        composeRule.waitForIdle()
        CollabTestSupport.waitFor("ui loaded") { !vm.uiState.value.loading }
        CollabTestSupport.waitFor("workers loaded") { vm.uiState.value.workers.any { it.id == "w-res" } }
        composeRule.waitForIdle()
        return launched
    }

    private fun viewModel(launched: ActivityScenario<MainActivity>): CollabViewModel {
        lateinit var vm: CollabViewModel
        launched.onActivity { vm = ViewModelProvider(it)[CollabViewModel::class.java] }
        return vm
    }

    private fun waitForTag(tag: String) {
        composeRule.waitUntil(20_000) {
            composeRule.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag(tag).assertIsDisplayed()
    }

}

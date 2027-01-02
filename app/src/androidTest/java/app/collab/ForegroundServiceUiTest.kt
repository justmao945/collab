package app.collab

import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.collab.model.WorkerSummary
import app.collab.session.DirectorForegroundService
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ForegroundServiceUiTest {
    @get:Rule
    val composeRule = createEmptyComposeRule()

    private lateinit var app: CollabApplication
    private var scenario: ActivityScenario<MainActivity>? = null

    @Before
    fun setUp() {
        app = CollabTestSupport.app()
        CollabTestSupport.grantPermissions()
    }

    @After
    fun tearDown() {
        runCatching { scenario?.close() }
        scenario = null
        runBlocking { app.container.closeForTests() }
    }

    @Test
    fun foregroundServiceRunsWhileDirectorHasActiveWorkersAndStopsWhenIdle() {
        assertTrue(runBlocking { app.container.resetForTests(FakeUiNodeGateway(), FakeUiKimiGateway()) })
        val launched = ActivityScenario.launch(MainActivity::class.java)
        scenario = launched
        val ref = java.util.concurrent.atomic.AtomicReference<CollabViewModel>()
        launched.onActivity { activity ->
            ref.set(ViewModelProvider(activity)[CollabViewModel::class.java])
        }
        val viewModel = requireNotNull(ref.get())
        CollabTestSupport.waitFor("ui loaded") { !viewModel.uiState.value.loading }
        composeRule.waitForIdle()

        val workers = app.container.stores!!.workers
        workers.replaceAuthoritative("node-1", 
            listOf(WorkerSummary(id = "w-service", name = "Runner", title = "Runner", status = "running", createdAt = 1, updatedAt = 1)),
        )
        CollabTestSupport.waitFor("Director foreground service started") {
            CollabTestSupport.shell("dumpsys activity services app.collab")
                .contains("DirectorForegroundService")
        }
        CollabTestSupport.waitFor("partial CPU wake lock held while active") {
            activePartialLocks().any { it.contains(DirectorForegroundService.WAKE_LOCK_TAG) }
        }
        CollabTestSupport.waitFor("Wi-Fi lock held while active") {
            CollabTestSupport.shell("dumpsys wifi").contains(DirectorForegroundService.WIFI_LOCK_TAG)
        }
        workers.replaceAuthoritative("node-1",
            listOf(WorkerSummary(id = "w-service", name = "Runner", title = "Runner", status = "idle", createdAt = 1, updatedAt = 2)),
        )
        CollabTestSupport.waitFor("Director foreground service stopped when idle") {
            !CollabTestSupport.shell("dumpsys activity services app.collab")
                .contains("DirectorForegroundService")
        }
        CollabTestSupport.waitFor("CPU wake lock released when idle") {
            activePartialLocks().none { it.contains(DirectorForegroundService.WAKE_LOCK_TAG) }
        }
        CollabTestSupport.waitFor("Wi-Fi lock released when idle") {
            !CollabTestSupport.shell("dumpsys wifi").contains(DirectorForegroundService.WIFI_LOCK_TAG)
        }
    }

    private fun activePartialLocks(): List<String> =
        CollabTestSupport.shell("dumpsys power")
            .lineSequence()
            .map { it.trim() }
            .filter { it.startsWith("PARTIAL_WAKE_LOCK") }
            .toList()
}

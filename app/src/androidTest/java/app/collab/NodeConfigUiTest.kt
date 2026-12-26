package app.collab

import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.collab.model.ChildProfile
import app.collab.model.NodeDevice
import app.collab.model.NodeLimits
import app.collab.model.NodeLogEntry
import app.collab.model.NodeModel
import app.collab.model.NodeProvider
import app.collab.model.NodeSettings
import app.collab.model.ProjectDetail
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NodeConfigUiTest {
    @get:Rule
    val composeRule = createEmptyComposeRule()

    private lateinit var app: CollabApplication
    private var scenario: ActivityScenario<MainActivity>? = null
    private lateinit var viewModel: CollabViewModel
    private lateinit var gateway: FakeUiNodeGateway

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
    fun projectsCrudUsesNativeFormsAndRevisions() {
        launch(configuredGateway())
        openNodeSettings()
        composeRule.onNodeWithTag("node_projects_row").performScrollTo().performClick()
        waitForTag("node_projects_screen")
        waitForTag("node_project_row_demo")
        composeRule.onNodeWithText("Demo Project").assertIsDisplayed()

        composeRule.onNodeWithTag("node_project_add").performClick()
        waitForTag("node_project_edit_screen")
        composeRule.onNodeWithTag("node_project_id_input").performTextReplacement("proj-new")
        composeRule.onNodeWithTag("node_project_name_input").performTextReplacement("New Project")
        composeRule.onNodeWithTag("node_project_root_input").performTextReplacement("/work/new")
        composeRule.onNodeWithTag("node_project_max_workers_input").performTextReplacement("5")
        composeRule.onNodeWithTag("node_project_save_button").performScrollTo().performClick()
        waitForTag("node_projects_screen")
        waitForTag("node_project_row_proj-new")
        val created = gateway.projectCreates.single()
        assertEquals("proj-new", created.id)
        assertEquals("New Project", created.name)
        assertEquals("/work/new", created.root)
        assertEquals(5, created.maxWorkers)
        assertNull(created.revision)

        composeRule.onNodeWithTag("node_project_row_demo").performScrollTo().performClick()
        waitForTag("node_project_edit_screen")
        waitForInput("node_project_name_input", "Demo Project")
        composeRule.onNodeWithTag("node_project_name_input").performTextReplacement("Demo Renamed")
        composeRule.onNodeWithTag("node_project_save_button").performScrollTo().performClick()
        waitForTag("node_projects_screen")
        CollabTestSupport.waitFor("project update request") { gateway.projectUpdates.size == 1 }
        val (updatedId, updatedDraft) = gateway.projectUpdates.single()
        assertEquals("demo", updatedId)
        assertEquals("Demo Renamed", updatedDraft.name)
        assertEquals("/work/demo", updatedDraft.root)
        assertEquals(2, updatedDraft.maxWorkers)
        assertEquals(3, updatedDraft.revision)
        waitForText("Demo Renamed")

        waitForTag("node_project_row_proj-new")
        composeRule.onNodeWithTag("node_project_row_proj-new").performScrollTo().performClick()
        waitForTag("node_project_edit_screen")
        composeRule.onNodeWithTag("node_project_delete_button").performScrollTo().performClick()
        waitForTag("node_project_delete_confirm")
        composeRule.onNodeWithTag("node_project_delete_confirm").performClick()
        waitForTag("node_projects_screen")
        CollabTestSupport.waitFor("deleted project row removed") {
            composeRule.onAllNodesWithTag("node_project_row_proj-new")
                .fetchSemanticsNodes().isEmpty()
        }
        assertEquals("proj-new" to 1, gateway.projectDeletes.single())
    }

    @Test
    fun modelsCrudUsesNativeFormsAndRevisions() {
        launch(configuredGateway())
        openNodeSettings()
        composeRule.onNodeWithTag("node_models_row").performScrollTo().performClick()
        waitForTag("node_models_screen")
        waitForTag("node_model_row_kimi")
        composeRule.onNodeWithText("Kimi K2").assertIsDisplayed()

        composeRule.onNodeWithTag("node_model_add").performClick()
        waitForTag("node_model_edit_screen")
        composeRule.onNodeWithTag("node_model_alias_input").performTextReplacement("new-model")
        composeRule.onNodeWithTag("node_model_name_input").performTextReplacement("New Model")
        composeRule.onNodeWithTag("node_model_provider_input").performTextReplacement("opencode-go")
        composeRule.onNodeWithTag("node_model_model_id_input").performTextReplacement("deepseek-v4.1-flash")
        composeRule.onNodeWithTag("node_model_efforts_input").performTextReplacement("low, high")
        composeRule.onNodeWithTag("node_model_default_effort_input").performTextReplacement("high")
        composeRule.onNodeWithTag("node_model_save_button").performScrollTo().performClick()
        waitForTag("node_models_screen")
        waitForTag("node_model_row_new-model")
        val created = gateway.modelCreates.single()
        assertEquals("new-model", created.alias)
        assertEquals("New Model", created.name)
        assertEquals("opencode-go", created.provider)
        assertEquals("deepseek-v4.1-flash", created.modelId)
        assertEquals(listOf("low", "high"), created.efforts)
        assertEquals("high", created.defaultEffort)
        assertNull(created.revision)

        composeRule.onNodeWithTag("node_model_row_kimi").performScrollTo().performClick()
        waitForTag("node_model_edit_screen")
        waitForInput("node_model_name_input", "Kimi K2")
        composeRule.onNodeWithTag("node_model_name_input").performTextReplacement("Kimi Updated")
        composeRule.onNodeWithTag("node_model_efforts_input").performTextReplacement("low, high, max")
        composeRule.onNodeWithTag("node_model_default_effort_input").performTextReplacement("max")
        composeRule.onNodeWithTag("node_model_save_button").performScrollTo().performClick()
        waitForTag("node_models_screen")
        CollabTestSupport.waitFor("model update request") { gateway.modelUpdates.size == 1 }
        val (updatedAlias, updatedDraft) = gateway.modelUpdates.single()
        assertEquals("kimi", updatedAlias)
        assertEquals("Kimi Updated", updatedDraft.name)
        assertEquals(listOf("low", "high", "max"), updatedDraft.efforts)
        assertEquals("max", updatedDraft.defaultEffort)
        assertEquals(2, updatedDraft.revision)
        waitForText("Kimi Updated")

        waitForTag("node_model_row_new-model")
        composeRule.onNodeWithTag("node_model_row_new-model").performScrollTo().performClick()
        waitForTag("node_model_edit_screen")
        composeRule.onNodeWithTag("node_model_delete_button").performScrollTo().performClick()
        waitForTag("node_model_delete_confirm")
        composeRule.onNodeWithTag("node_model_delete_confirm").performClick()
        waitForTag("node_models_screen")
        CollabTestSupport.waitFor("deleted model row removed") {
            composeRule.onAllNodesWithTag("node_model_row_new-model")
                .fetchSemanticsNodes().isEmpty()
        }
        assertEquals("new-model" to 1, gateway.modelDeletes.single())
    }

    @Test
    fun providerKeysAreWriteOnlyClearedAndNeverStoredLocally() {
        launch(configuredGateway())
        openNodeSettings()
        composeRule.onNodeWithTag("node_providers_row").performScrollTo().performClick()
        waitForTag("node_providers_screen")
        waitForTag("node_provider_card_kimi-code")
        assertEquals("Not configured", textOf("node_provider_status_kimi-code"))
        assertEquals("Configured", textOf("node_provider_status_opencode-go"))
        composeRule.onNodeWithTag("node_provider_save_kimi-code").assertIsNotEnabled()

        val secret = "sk-ui-secret-value"
        composeRule.onNodeWithTag("node_provider_key_kimi-code")
            .performScrollTo()
            .performTextInput(secret)
        composeRule.waitForIdle()
        val shownKey = inputText("node_provider_key_kimi-code")
        assertTrue("password field should contain input", shownKey.isNotEmpty())
        assertFalse("password field must mask the key", shownKey.contains(secret))
        composeRule.onNodeWithTag("node_provider_save_kimi-code").performScrollTo().performClick()
        CollabTestSupport.waitFor("provider key save request") {
            gateway.providerKeySaves == listOf("kimi-code")
        }
        composeRule.waitUntil(10_000) {
            textOf("node_provider_status_kimi-code") == "Configured"
        }
        waitForInput("node_provider_key_kimi-code", "")
        assertEquals("only provider id is recorded", listOf("kimi-code"), gateway.providerKeySaves)
        assertTrue(
            "fake gateway calls must never contain the key",
            gateway.calls.none { it.contains(secret) },
        )
        assertNull("Director Kimi key stays separate", runBlocking { app.container.readApiKey() })
        assertFalse(
            "secret must not survive in UI state",
            viewModel.uiState.value.toString().contains(secret),
        )

        composeRule.onNodeWithTag("node_provider_clear_kimi-code").performScrollTo().performClick()
        CollabTestSupport.waitFor("provider key clear request") {
            gateway.providerKeyClears == listOf("kimi-code")
        }
        composeRule.waitUntil(10_000) {
            textOf("node_provider_status_kimi-code") == "Not configured"
        }
        assertTrue(gateway.calls.none { it.contains(secret) })
        assertNull("no provider key persisted as the Director key", runBlocking { app.container.readApiKey() })
    }

    @Test
    fun nodeSettingsPreservesHiddenAdvancedLimitsAndHandlesRevisionConflict() {
        val initialLimits = testLimits()
        val configured = configuredGateway().apply {
            nodeSettings = NodeSettings(
                nodeName = "Test Node",
                publicOrigin = CollabTestSupport.TEST_ORIGIN,
                limits = initialLimits,
                revision = 4,
                version = "1.4.0",
                listen = "0.0.0.0:7443",
                dataDir = "/data/collab",
                startedAt = "2026-12-26T00:00:00Z",
                epoch = "epoch-1",
                headSeq = 12,
            )
        }
        launch(configured)
        openNodeSettings()
        composeRule.onNodeWithTag("node_config_row").performScrollTo().performClick()
        waitForTag("node_config_screen")
        waitForTag("node_config_node_name")
        waitForInput("node_config_node_name", "Test Node")

        composeRule.onNodeWithTag("node_config_runtime_version").performScrollTo()
        assertEquals("Version: 1.4.0", textOf("node_config_runtime_version"))
        composeRule.onNodeWithTag("node_config_runtime_listen").performScrollTo()
        assertEquals("Listen: 0.0.0.0:7443", textOf("node_config_runtime_listen"))
        composeRule.onNodeWithTag("node_config_runtime_data_dir").performScrollTo()
        assertEquals("Data directory: /data/collab", textOf("node_config_runtime_data_dir"))
        composeRule.onNodeWithTag("node_config_runtime_started_at").performScrollTo()
        assertEquals("Started: 2026-12-26T00:00:00Z", textOf("node_config_runtime_started_at"))
        assertTrue(
            "advanced limits start collapsed",
            composeRule.onAllNodesWithTag("node_config_advanced").fetchSemanticsNodes().isEmpty(),
        )

        composeRule.onNodeWithTag("node_config_advanced_toggle").performScrollTo().performClick()
        waitForTag("node_config_advanced")
        composeRule.onNodeWithTag("node_limit_max_active_workers")
            .performScrollTo()
            .performTextReplacement("24")
        composeRule.waitForIdle()
        assertEquals("24", inputText("node_limit_max_active_workers"))
        composeRule.onNodeWithTag("node_config_advanced_toggle").performScrollTo().performClick()
        CollabTestSupport.waitFor("advanced limits collapsed") {
            composeRule.onAllNodesWithTag("node_config_advanced")
                .fetchSemanticsNodes().isEmpty()
        }

        composeRule.onNodeWithTag("node_config_node_name")
            .performScrollTo()
            .performTextReplacement("Renamed Node")
        composeRule.onNodeWithTag("node_config_public_origin")
            .performScrollTo()
            .performTextReplacement("http://192.168.1.21:7443")
        composeRule.onNodeWithTag("node_config_save_button").performScrollTo().performClick()
        CollabTestSupport.waitFor("node settings save request") {
            gateway.nodeSettingsWrites.size == 1
        }
        val firstWrite = gateway.nodeSettingsWrites.single()
        assertEquals("Renamed Node", firstWrite.nodeName)
        assertEquals("http://192.168.1.21:7443", firstWrite.publicOrigin)
        assertEquals(4, firstWrite.revision)
        assertEquals(initialLimits.copy(maxActiveWorkers = 24), firstWrite.limits)

        CollabTestSupport.waitFor("node settings saved") {
            gateway.nodeSettings.revision == 5 &&
                viewModel.uiState.value.nodeSettings?.revision == 5
        }
        assertEquals("Renamed Node", viewModel.uiState.value.pairedNode?.nodeName)
        assertEquals(
            "Renamed Node",
            runBlocking { app.container.stores!!.cache.getPaired()?.nodeName },
        )
        waitForInput("node_config_node_name", "Renamed Node")

        gateway.nodeSettingsConflictsRemaining = 1
        composeRule.onNodeWithTag("node_config_node_name")
            .performScrollTo()
            .performTextReplacement("After Conflict")
        composeRule.onNodeWithTag("node_config_save_button").performScrollTo().performClick()
        CollabTestSupport.waitFor("conflicting settings attempt") {
            gateway.nodeSettingsWrites.size == 2
        }
        CollabTestSupport.waitFor("conflict reloads fresh revision") {
            viewModel.uiState.value.nodeSettings?.revision == 6
        }
        waitForText("This item changed on the Agent Node. Reloaded the latest values; try again.")
        composeRule.onNodeWithTag("node_config_node_name").performScrollTo()
        waitForInput("node_config_node_name", "Renamed Node")

        composeRule.onNodeWithTag("node_config_node_name")
            .performScrollTo()
            .performTextReplacement("Retry Saved")
        composeRule.onNodeWithTag("node_config_public_origin")
            .performScrollTo()
            .performTextReplacement("http://192.168.1.22:7443")
        composeRule.onNodeWithTag("node_config_save_button").performScrollTo().performClick()
        CollabTestSupport.waitFor("retried settings save") {
            gateway.nodeSettingsWrites.size == 3 &&
                viewModel.uiState.value.nodeSettings?.revision == 7 &&
                viewModel.uiState.value.pairedNode?.nodeName == "Retry Saved"
        }
        val retryWrite = gateway.nodeSettingsWrites.last()
        assertEquals(6, retryWrite.revision)
        assertEquals("Retry Saved", retryWrite.nodeName)
        assertEquals("http://192.168.1.22:7443", retryWrite.publicOrigin)
        assertEquals(initialLimits.copy(maxActiveWorkers = 24), retryWrite.limits)
        assertEquals("Retry Saved", viewModel.uiState.value.pairedNode?.nodeName)
    }

    @Test
    fun profilesRowOpensExistingEditorAndSavesPromptFromNodeContext() {
        val configured = configuredGateway().apply {
            profiles = listOf(
                ChildProfile(
                    id = "p1",
                    slug = "builder",
                    name = "Builder",
                    intendedUse = "Write code",
                    prompt = "Original prompt",
                    modelAlias = "kimi",
                    effort = "high",
                    revision = 2,
                ),
            )
        }
        launch(configured)
        openNodeSettings()
        composeRule.onNodeWithTag("node_profiles_row").performScrollTo().performClick()
        waitForTag("settings_child_agents_screen")
        waitForTag("profile_row_p1")
        composeRule.onNodeWithTag("profile_row_p1").performScrollTo().performClick()
        waitForTag("child_profile_edit_screen")
        waitForTag("profile_prompt_input")
        waitForInput("profile_prompt_input", "Original prompt")
        composeRule.onNodeWithTag("profile_prompt_input")
            .performScrollTo()
            .performTextReplacement("Updated prompt")
        composeRule.onNodeWithTag("profile_save_button").performScrollTo().performClick()
        waitForTag("settings_child_agents_screen")
        CollabTestSupport.waitFor("profile prompt save") { gateway.profileWrites.size == 1 }
        val write = gateway.profileWrites.single()
        assertEquals("Updated prompt", write.prompt)
        assertEquals("p1", write.id)
        assertEquals(2, write.revision)
        composeRule.onNodeWithTag("top_bar_back").performClick()
        waitForTag("settings_node_screen")
        composeRule.onNodeWithTag("top_bar_back").performClick()
        waitForTag("settings_screen")
    }

    @Test
    fun devicesAndLogsAreReadOnlyLists() {
        launch(configuredGateway())
        openNodeSettings()
        composeRule.onNodeWithTag("node_devices_row").performScrollTo().performClick()
        waitForTag("node_devices_screen")
        waitForTag("node_device_dev-fixture")
        composeRule.onNodeWithText("Fixture Phone").assertIsDisplayed()
        assertTrue(
            composeRule.onAllNodesWithText("Connected", useUnmergedTree = true)
                .fetchSemanticsNodes().isNotEmpty(),
        )
        composeRule.onNodeWithTag("node_device_dev-revoked").performScrollTo().assertIsDisplayed()
        assertTrue(
            composeRule.onAllNodesWithText("Revoked", useUnmergedTree = true)
                .fetchSemanticsNodes().isNotEmpty(),
        )
        assertTrue(gateway.calls.contains("getDevices"))

        composeRule.onNodeWithTag("top_bar_back").performClick()
        waitForTag("settings_node_screen")
        composeRule.onNodeWithTag("node_logs_row").performScrollTo().performClick()
        waitForTag("node_logs_screen")
        waitForTag("node_log_11")
        composeRule.onNodeWithText("fixture ready").assertIsDisplayed()
        assertTrue(gateway.calls.contains("getLogs:200"))
    }

    private fun configuredGateway(): FakeUiNodeGateway = FakeUiNodeGateway().apply {
        nodeSettings = NodeSettings(
            nodeName = "Test Node",
            publicOrigin = CollabTestSupport.TEST_ORIGIN,
            limits = testLimits(),
            revision = 4,
            version = "1.4.0",
            listen = "0.0.0.0:7443",
            dataDir = "/data/collab",
            startedAt = "2026-12-26T00:00:00Z",
            epoch = "epoch-1",
            headSeq = 12,
        )
        projectDetails = listOf(
            ProjectDetail(
                id = "demo",
                name = "Demo Project",
                root = "/work/demo",
                maxWorkers = 2,
                activeWorkers = 1,
                revision = 3,
            ),
        )
        nodeModels = listOf(
            NodeModel(
                alias = "kimi",
                name = "Kimi K2",
                provider = "kimi-code",
                modelId = "k3.1-pro",
                efforts = listOf("low", "high"),
                defaultEffort = "high",
                revision = 2,
            ),
        )
        providers = listOf(
            NodeProvider(id = "kimi-code", name = "Kimi Code", configured = false),
            NodeProvider(id = "opencode-go", name = "OpenCode Go", configured = true),
        )
        devices = listOf(
            NodeDevice(
                id = "dev-fixture",
                name = "Fixture Phone",
                createdAt = "2026-12-26T00:00:00Z",
                lastSeenAt = "2026-12-26T00:05:00Z",
                revokedAt = "",
                connected = true,
            ),
            NodeDevice(
                id = "dev-revoked",
                name = "Old Phone",
                createdAt = "2026-12-25T00:00:00Z",
                lastSeenAt = "2026-12-25T01:00:00Z",
                revokedAt = "2026-12-25T02:00:00Z",
                connected = false,
            ),
        )
        logs = listOf(
            NodeLogEntry(
                id = 11,
                ts = "2026-12-26T00:00:00Z",
                level = "info",
                source = "node",
                message = "fixture ready",
            ),
        )
    }

    private fun testLimits(): NodeLimits = NodeLimits(
        maxActiveWorkers = 16,
        maxRequestBytes = 1_048_576,
        maxBriefBytes = 65_536,
        maxMessageBytes = 262_144,
        maxPromptBytes = 524_288,
        maxReadBytes = 262_144,
        maxReadLines = 2000,
        maxReadFileBytes = 1_048_576,
        maxDirectoryEntries = 500,
        eventRetention = 10_000,
        eventReplayLimit = 200,
        pairingCodeTTLSeconds = 600,
        toolTimeoutSeconds = 120,
        abortGraceSeconds = 10,
        logRetention = 2000,
        maxDevices = 50,
        maxProfiles = 100,
    )

    private fun launch(configured: FakeUiNodeGateway) {
        gateway = configured
        assertTrue(runBlocking { app.container.resetForTests(configured, FakeUiKimiGateway()) })
        runBlocking {
            app.container.stores!!.cache.savePaired(CollabTestSupport.pairedNode())
        }
        val launched = ActivityScenario.launch(MainActivity::class.java)
        scenario = launched
        launched.onActivity { activity ->
            viewModel = ViewModelProvider(activity)[CollabViewModel::class.java]
        }
        CollabTestSupport.waitFor("ui loaded") {
            !viewModel.uiState.value.loading && viewModel.uiState.value.pairedNode != null
        }
        composeRule.waitForIdle()
    }

    private fun openNodeSettings() {
        composeRule.onNodeWithTag("composer_functions_button").performClick()
        waitForTag("function_sheet")
        composeRule.onNodeWithTag("function_item_settings").performClick()
        waitForTag("settings_screen")
        composeRule.onNodeWithTag("settings_node").performScrollTo().performClick()
        waitForTag("settings_node_screen")
    }

    private fun waitForTag(tag: String) {
        composeRule.waitUntil(10_000) {
            composeRule.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.waitForIdle()
    }

    private fun waitForText(text: String) {
        composeRule.waitUntil(10_000) {
            composeRule.onAllNodesWithText(text, substring = true, useUnmergedTree = true)
                .fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.waitForIdle()
    }

    private fun waitForInput(tag: String, expected: String) {
        composeRule.waitUntil(10_000) { inputText(tag) == expected }
        composeRule.waitForIdle()
    }

    private fun inputText(tag: String): String {
        val node = composeRule.onNodeWithTag(tag).fetchSemanticsNode()
        return node.config.getOrNull(SemanticsProperties.EditableText)?.text
            ?: node.config.getOrNull(SemanticsProperties.Text)?.joinToString("") { it.text }
            ?: ""
    }

    private fun textOf(tag: String): String {
        val node = composeRule.onNodeWithTag(tag).fetchSemanticsNode()
        return node.config.getOrNull(SemanticsProperties.EditableText)?.text
            ?: node.config.getOrNull(SemanticsProperties.Text)?.joinToString("") { it.text }
            ?: ""
    }

}

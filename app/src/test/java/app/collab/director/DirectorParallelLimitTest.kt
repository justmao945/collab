package app.collab.director

import app.collab.FakeNodeDataStore
import app.collab.FakeNodeGateway
import app.collab.FakePendingPromptDao
import app.collab.FakeSettingsDao
import app.collab.FakeTimelineDao
import app.collab.FakeTodoDao
import app.collab.FakeTriggerDao
import app.collab.InlineTestRunner
import app.collab.TEST_CHANNEL_KEY
import app.collab.data.ChatStore
import app.collab.data.SettingsStore
import app.collab.data.TodoStore
import app.collab.data.WorkerSummaryStore
import app.collab.fakeNodeAgents
import app.collab.model.DEFAULT_AGENT_PROMPT
import app.collab.model.DEFAULT_MAX_PARALLEL_TASKS
import app.collab.model.MAX_MAX_PARALLEL_TASKS
import app.collab.model.MIN_MAX_PARALLEL_TASKS
import app.collab.model.ModelToolCall
import app.collab.model.ProjectInfo
import app.collab.model.WorkerSummary
import app.collab.net.NodeJson
import app.collab.storage.JvmAesGcmCipher
import app.collab.storage.SecretBox
import app.collab.testLanEndpoint
import app.collab.model.PairedNode
import javax.crypto.KeyGenerator
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class DirectorParallelLimitTest {
    private lateinit var nodeData: FakeNodeDataStore
    private lateinit var gateway: FakeNodeGateway
    private lateinit var settings: SettingsStore
    private lateinit var workers: WorkerSummaryStore
    private lateinit var tools: DirectorTools

    @Before
    fun setUp() {
        nodeData = FakeNodeDataStore(
            paired = PairedNode(
                nodeId = "node-1",
                nodeName = "Studio",
                key = TEST_CHANNEL_KEY,
                endpoints = listOf(testLanEndpoint("127.0.0.1", 7443)),
                deviceId = "device-1",
                token = "token-1",
                pairedAt = 1,
            ),
        )
        gateway = FakeNodeGateway()
        settings = SettingsStore(
            FakeSettingsDao(),
            SecretBox(JvmAesGcmCipher(KeyGenerator.getInstance("AES").apply { init(256) }.generateKey())),
        )
        workers = WorkerSummaryStore()
        tools = DirectorTools(
            todos = TodoStore(FakeTodoDao(), clock = { 1000L }),
            settings = settings,
            memory = testMemoryStore(settings, { 1000L }),
            cache = nodeData,
            workers = workers,
            gateway = gateway,
            directorGateway = FakeKimiGateway(),
            chat = ChatStore(
                timelineDao = FakeTimelineDao(),
                pendingPromptDao = FakePendingPromptDao(),
                triggerDao = FakeTriggerDao(),
                transactions = InlineTestRunner,
                clock = { 1000L },
            ),
            clock = { 1000L },
        )
        nodeData.catalog.replace(
            "node-1",
            listOf(ProjectInfo("p1", "App", "/work/p1", 0)),
            fakeNodeAgents(ompConfigured = true),
        )
    }

    @Test
    fun basePromptRequiresTodoFirstConflictFreeParallelWorkAndInjectsLimit() = runTest {
        assertTrue(DEFAULT_AGENT_PROMPT.contains("todo-first parallel execution"))
        assertTrue(DEFAULT_AGENT_PROMPT.contains("todo tool"))
        assertTrue(DEFAULT_AGENT_PROMPT.contains("conflict-free subtasks"))
        assertTrue(DEFAULT_AGENT_PROMPT.contains("disjoint file/module write scopes"))
        assertTrue(DEFAULT_AGENT_PROMPT.contains("multiple task start calls"))
        assertTrue(DEFAULT_AGENT_PROMPT.contains("task wait"))

        val system = DirectorPrompt.systemPrompt(directorToolSpecs(), maxParallelTasks = 2)
        assertTrue(system.startsWith(DEFAULT_AGENT_PROMPT))
        assertTrue(system.contains("Max parallel child tasks: 2"))
        assertTrue(system.contains("max_parallel_reached"))
        assertTrue(
            DirectorPrompt.systemPrompt(directorToolSpecs())
                .contains("Max parallel child tasks: $DEFAULT_MAX_PARALLEL_TASKS"),
        )
    }

    @Test
    fun maxParallelSettingPersistsObservesAndClampsValues() = runTest {
        assertEquals(DEFAULT_MAX_PARALLEL_TASKS, settings.getMaxParallelTasks())
        settings.setMaxParallelTasks(2)
        assertEquals(2, settings.getMaxParallelTasks())
        assertEquals(2, settings.observeMaxParallelTasks().first())

        settings.setMaxParallelTasks(99)
        assertEquals(MAX_MAX_PARALLEL_TASKS, settings.getMaxParallelTasks())
        settings.setMaxParallelTasks(0)
        assertEquals(MIN_MAX_PARALLEL_TASKS, settings.getMaxParallelTasks())

        settings.putSetting(SettingsStore.KEY_MAX_PARALLEL_TASKS, "invalid")
        assertEquals(DEFAULT_MAX_PARALLEL_TASKS, settings.getMaxParallelTasks())
    }

    @Test
    fun taskStartEnforcesConfiguredLimitAndResumesWhenSlotFrees() = runTest {
        settings.setMaxParallelTasks(2)
        workers.replaceAuthoritative(
            "node-1",
            listOf(
                WorkerSummary(id = "active-1", projectId = "p1", status = "running", updatedAt = 100),
                WorkerSummary(id = "active-2", projectId = "p1", status = "queued", updatedAt = 100),
            ),
        )

        val blocked = startTask("call-blocked", "Blocked task")
        assertEquals("max_parallel_reached", errorCode(blocked))
        assertTrue(gateway.workerCreateRequests.isEmpty())

        // One task finishes: one slot is free for exactly one new child task.
        workers.replaceAuthoritative(
            "node-1",
            listOf(
                WorkerSummary(id = "active-1", projectId = "p1", status = "running", updatedAt = 200),
                WorkerSummary(id = "active-2", projectId = "p1", status = "idle", updatedAt = 200),
            ),
        )
        val started = startTask("call-allowed", "Allowed task")
        assertTrue(parse(started).containsKey("id"))
        assertEquals(1, gateway.workerCreateRequests.size)

        // The newly queued worker fills the second slot again.
        val blockedAgain = startTask("call-blocked-2", "Another task")
        assertEquals("max_parallel_reached", errorCode(blockedAgain))
        assertEquals(1, gateway.workerCreateRequests.size)
    }

    private suspend fun startTask(callId: String, brief: String): String = tools.execute(
        ModelToolCall(
            id = callId,
            name = "task",
            arguments = """{"action":"start","projectId":"p1","tier":"good","name":"$brief","brief":"$brief"}""",
        ),
        "assistant:parallel-test",
    )

    private fun parse(raw: String): JsonObject = NodeJson.parseToJsonElement(raw) as JsonObject

    private fun errorCode(raw: String): String =
        parse(raw)["error"]!!.jsonObject["code"]!!.jsonPrimitive.content
}

package app.collab

import app.collab.model.NodeAgentDetail
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ChildAgentsControllerTest {
    private val error = UiText(123)

    private fun detail(id: String, name: String): NodeAgentDetail =
        NodeAgentDetail(id = id, name = name, description = "$name description")

    private fun controller(
        scope: CoroutineScope,
        state: () -> CollabUiState,
        update: ((CollabUiState) -> CollabUiState) -> Unit,
        fetchDetail: suspend (String, String?) -> Result<NodeAgentDetail>,
    ) = ChildAgentsController(
        scope = scope,
        fetchDetail = fetchDetail,
        saveExecutor = {},
        currentRoute = { state().route },
        update = update,
        errorText = { error },
        setMessage = {},
    )

    @Test
    fun reloadingSameAgentKeepsCachedDetailVisibleWithoutLoadingFlash() = runTest {
        val cached = detail("small", "Small Worker")
        val refreshed = detail("small", "Small Worker v2")
        var state = CollabUiState(
            route = AppRoute.ChildAgentDetail("small", "node-1"),
            childAgentDetail = cached,
        )
        val gate = CompletableDeferred<Result<NodeAgentDetail>>()
        var calls = 0
        val controller = controller(
            scope = this,
            state = { state },
            update = { transform -> state = transform(state) },
            fetchDetail = { _, _ ->
                calls += 1
                if (calls == 1) Result.success(cached) else gate.await()
            },
        )

        controller.loadDetail("small", "node-1")
        advanceUntilIdle()
        assertEquals(cached, state.childAgentDetail)
        assertFalse(state.childAgentDetailLoading)

        controller.loadDetail("small", "node-1")
        assertEquals("same-key refresh keeps the cached detail", cached, state.childAgentDetail)
        assertFalse("same-key refresh must not show a full-screen spinner", state.childAgentDetailLoading)
        assertNull(state.childAgentDetailError)

        gate.complete(Result.success(refreshed))
        advanceUntilIdle()
        assertEquals(refreshed, state.childAgentDetail)
        assertFalse(state.childAgentDetailLoading)
        assertNull(state.childAgentDetailError)
    }

    @Test
    fun differentAgentClearsCachedDetailAndShowsLoading() = runTest {
        val small = detail("small", "Small Worker")
        val slow = detail("slow", "Slow Worker")
        var state = CollabUiState(
            route = AppRoute.ChildAgentDetail("small", "node-1"),
            childAgentDetail = small,
        )
        val gate = CompletableDeferred<Result<NodeAgentDetail>>()
        val controller = controller(
            scope = this,
            state = { state },
            update = { transform -> state = transform(state) },
            fetchDetail = { agentId, _ ->
                if (agentId == "slow") gate.await() else Result.success(small)
            },
        )

        controller.loadDetail("small", "node-1")
        advanceUntilIdle()
        assertEquals(small, state.childAgentDetail)

        state = state.copy(route = AppRoute.ChildAgentDetail("slow", "node-1"))
        controller.loadDetail("slow", "node-1")
        assertNull("switching agents must not show the previous agent", state.childAgentDetail)
        assertTrue(state.childAgentDetailLoading)

        gate.complete(Result.success(slow))
        advanceUntilIdle()
        assertEquals(slow, state.childAgentDetail)
        assertFalse(state.childAgentDetailLoading)
    }

    @Test
    fun failedRefreshKeepsCachedDetailAndDoesNotSurfaceError() = runTest {
        val cached = detail("small", "Small Worker")
        var state = CollabUiState(
            route = AppRoute.ChildAgentDetail("small", "node-1"),
            childAgentDetail = cached,
        )
        var calls = 0
        val controller = controller(
            scope = this,
            state = { state },
            update = { transform -> state = transform(state) },
            fetchDetail = { _, _ ->
                calls += 1
                if (calls == 1) Result.success(cached)
                else Result.failure(IllegalStateException("offline"))
            },
        )

        controller.loadDetail("small", "node-1")
        advanceUntilIdle()
        controller.loadDetail("small", "node-1")
        advanceUntilIdle()

        assertEquals(cached, state.childAgentDetail)
        assertFalse(state.childAgentDetailLoading)
        assertNull(state.childAgentDetailError)
    }

    @Test
    fun firstLoadFailureClearsDetailAndShowsError() = runTest {
        var state = CollabUiState(route = AppRoute.ChildAgentDetail("small", "node-1"))
        val controller = controller(
            scope = this,
            state = { state },
            update = { transform -> state = transform(state) },
            fetchDetail = { _, _ -> Result.failure(IllegalStateException("offline")) },
        )

        controller.loadDetail("small", "node-1")
        assertTrue(state.childAgentDetailLoading)
        advanceUntilIdle()

        assertNull(state.childAgentDetail)
        assertFalse(state.childAgentDetailLoading)
        assertEquals(error, state.childAgentDetailError)
    }

    @Test
    fun resultForLeftRouteIsDiscarded() = runTest {
        val small = detail("small", "Small Worker")
        var state = CollabUiState(route = AppRoute.ChildAgentDetail("small", "node-1"))
        val gate = CompletableDeferred<Result<NodeAgentDetail>>()
        val controller = controller(
            scope = this,
            state = { state },
            update = { transform -> state = transform(state) },
            fetchDetail = { _, _ -> gate.await() },
        )

        controller.loadDetail("small", "node-1")
        runCurrent()
        state = state.copy(route = AppRoute.ChildAgents)
        gate.complete(Result.success(small))
        advanceUntilIdle()

        assertNull(state.childAgentDetail)
    }
}

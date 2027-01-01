package app.collab

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class RouteStackTest {
    @Test
    fun pushBuildsHistoryFromChatAndIgnoresSameRoute() {
        assertEquals(listOf(AppRoute.Chat), RouteStack.push(emptyList(), AppRoute.Chat, AppRoute.Tasks))
        assertEquals(
            listOf(AppRoute.Chat, AppRoute.Tasks),
            RouteStack.push(listOf(AppRoute.Chat), AppRoute.Tasks, AppRoute.WorkerDetail("w1")),
        )
        assertEquals(
            listOf(AppRoute.Chat),
            RouteStack.push(listOf(AppRoute.Chat), AppRoute.Tasks, AppRoute.Tasks),
        )
        assertEquals(
            emptyList<AppRoute>(),
            RouteStack.push(listOf(AppRoute.Chat), AppRoute.Tasks, AppRoute.Chat),
        )
    }

    @Test
    fun detailToDetailReplacesAndKeepsOrigin() {
        val childOrigin = listOf(AppRoute.Chat, AppRoute.Settings, AppRoute.Node)
        assertEquals(
            childOrigin,
            RouteStack.push(
                childOrigin,
                AppRoute.ChildAgentDetail("small", "node-1"),
                AppRoute.ChildAgentDetail("slow", "node-1"),
            ),
        )
        val providerOrigin = listOf(AppRoute.Chat, AppRoute.Settings, AppRoute.LargeModels)
        assertEquals(
            providerOrigin,
            RouteStack.push(
                providerOrigin,
                AppRoute.ProviderDetail("kimi-code"),
                AppRoute.ProviderDetail("opencode-go"),
            ),
        )
    }

    @Test
    fun replaceFinishesTransientScreenWithoutKeepingItInHistory() {
        val stack = listOf(AppRoute.Chat, AppRoute.Settings, AppRoute.Node)
        val replaced = RouteStack.replace(stack, AppRoute.PairScanner, AppRoute.Node)
        assertEquals(stack, replaced)
        val back = RouteStack.pop(replaced, AppRoute.Node)
        assertEquals(AppRoute.Settings, back.route)
        assertEquals(listOf(AppRoute.Chat), back.stack)
        assertEquals(emptyList<AppRoute>(), RouteStack.replace(stack, AppRoute.PairScanner, AppRoute.Chat))
        assertEquals(stack, RouteStack.replace(stack, AppRoute.PairScanner, AppRoute.PairScanner))
    }

    @Test
    fun pairingSuccessReplaceThenBackNeverReturnsToPairScanner() {
        val toSettings = RouteStack.push(emptyList(), AppRoute.Chat, AppRoute.Settings)
        val toNode = RouteStack.push(toSettings, AppRoute.Settings, AppRoute.Node)
        val toScanner = RouteStack.push(toNode, AppRoute.Node, AppRoute.PairScanner)
        val afterPairing = RouteStack.replace(toScanner, AppRoute.PairScanner, AppRoute.Node)
        assertEquals(listOf(AppRoute.Chat, AppRoute.Settings, AppRoute.Node), afterPairing)
        val back = RouteStack.pop(afterPairing, AppRoute.Node)
        assertEquals(AppRoute.Settings, back.route)
        assertEquals(listOf(AppRoute.Chat), back.stack)
        val secondBack = RouteStack.pop(back.stack, back.route)
        assertEquals(AppRoute.Chat, secondBack.route)
        assertEquals(emptyList<AppRoute>(), secondBack.stack)
    }

    @Test
    fun popUnwindsOneLevelAtATimeAndFallsBackToChat() {
        assertEquals(
            RouteStack.BackResult(listOf(AppRoute.Chat), AppRoute.Tasks),
            RouteStack.pop(listOf(AppRoute.Chat, AppRoute.Tasks), AppRoute.WorkerDetail("w1")),
        )
        assertEquals(
            RouteStack.BackResult(emptyList(), AppRoute.Chat),
            RouteStack.pop(listOf(AppRoute.Chat), AppRoute.Tasks),
        )
        assertEquals(
            RouteStack.BackResult(emptyList(), AppRoute.Chat),
            RouteStack.pop(emptyList(), AppRoute.WorkerDetail("w1")),
        )
        assertEquals(
            RouteStack.BackResult(emptyList(), AppRoute.Chat),
            RouteStack.pop(listOf(AppRoute.Chat), AppRoute.Chat),
        )
    }

    @Test
    fun chainedWorkerDetailBackUnwindsOneWorkerAtATimeToChat() {
        val stack1 = RouteStack.push(emptyList(), AppRoute.Chat, AppRoute.WorkerDetail("w1"))
        val stack2 = RouteStack.push(stack1, AppRoute.WorkerDetail("w1"), AppRoute.WorkerDetail("w2"))
        val back1 = RouteStack.pop(stack2, AppRoute.WorkerDetail("w2"))
        assertEquals(AppRoute.WorkerDetail("w1"), back1.route)
        assertEquals(listOf(AppRoute.Chat), back1.stack)
        val back2 = RouteStack.pop(back1.stack, back1.route)
        assertEquals(AppRoute.Chat, back2.route)
        assertEquals(emptyList<AppRoute>(), back2.stack)
    }

    @Test
    fun capKeepsRootChatAtBoundedDepth() {
        var stack = emptyList<AppRoute>()
        var current: AppRoute = AppRoute.Chat
        for (index in 0 until 30) {
            val next: AppRoute = AppRoute.WorkerDetail("w$index")
            stack = RouteStack.push(stack, current, next)
            current = next
        }
        assertEquals(RouteStack.MAX_DEPTH, stack.size)
        assertEquals(AppRoute.Chat, stack.first())
        assertEquals(emptyList<AppRoute>(), RouteStack.push(emptyList(), AppRoute.Chat, AppRoute.Chat))
    }

    @Test
    fun encodeDecodeRoundTripsAndNormalizes() {
        val stack = listOf(AppRoute.Chat, AppRoute.Settings, AppRoute.Tasks)
        assertEquals(stack, RouteStack.decode(RouteStack.encode(stack)))
        assertNull(RouteStack.decode(null))
        assertEquals(emptyList<AppRoute>(), RouteStack.decode(emptyList()))
        assertEquals(
            listOf(AppRoute.Chat, AppRoute.Settings, AppRoute.Tasks),
            RouteStack.decode(listOf("settings", "tasks")),
        )
    }
}

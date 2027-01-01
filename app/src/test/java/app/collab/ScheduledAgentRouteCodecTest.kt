package app.collab

import org.junit.Assert.assertEquals
import org.junit.Test

class ScheduledAgentRouteCodecTest {
    @Test
    fun encodeDecodeRoundTripsScheduledRoutes() {
        assertEquals("settings:agents:scheduled", RouteCodec.encode(AppRoute.ScheduledAgent))
        assertEquals(
            "settings:agents:scheduled-model",
            RouteCodec.encode(AppRoute.ScheduledAgentModel),
        )
        assertEquals(AppRoute.ScheduledAgent, RouteCodec.decode("settings:agents:scheduled"))
        assertEquals(
            AppRoute.ScheduledAgentModel,
            RouteCodec.decode("settings:agents:scheduled-model"),
        )
        assertEquals(AppRoute.ScheduledAgent, RouteCodec.decode(RouteCodec.encode(AppRoute.ScheduledAgent)))
        assertEquals(
            AppRoute.ScheduledAgentModel,
            RouteCodec.decode(RouteCodec.encode(AppRoute.ScheduledAgentModel)),
        )
    }

    @Test
    fun parentMapsScheduledRoutesToAgentsAndScheduledAgent() {
        assertEquals(AppRoute.Agents, RouteCodec.parent(AppRoute.ScheduledAgent))
        assertEquals(AppRoute.ScheduledAgent, RouteCodec.parent(AppRoute.ScheduledAgentModel))
    }

    @Test
    fun backStackUnwindsScheduledModelToScheduledAgentToAgents() {
        var stack = RouteStack.push(emptyList(), AppRoute.Chat, AppRoute.Settings)
        stack = RouteStack.push(stack, AppRoute.Settings, AppRoute.Agents)
        stack = RouteStack.push(stack, AppRoute.Agents, AppRoute.ScheduledAgent)
        stack = RouteStack.push(stack, AppRoute.ScheduledAgent, AppRoute.ScheduledAgentModel)
        assertEquals(
            listOf(
                AppRoute.Chat,
                AppRoute.Settings,
                AppRoute.Agents,
                AppRoute.ScheduledAgent,
            ),
            stack,
        )
        assertEquals(
            listOf(
                AppRoute.Chat,
                AppRoute.Settings,
                AppRoute.Agents,
                AppRoute.ScheduledAgent,
                AppRoute.ScheduledAgentModel,
            ),
            RouteStack.decode(RouteStack.encode(stack + AppRoute.ScheduledAgentModel)),
        )

        val backFromModel = RouteStack.pop(stack, AppRoute.ScheduledAgentModel)
        assertEquals(AppRoute.ScheduledAgent, backFromModel.route)
        assertEquals(listOf(AppRoute.Chat, AppRoute.Settings, AppRoute.Agents), backFromModel.stack)

        val backFromScheduled = RouteStack.pop(backFromModel.stack, backFromModel.route)
        assertEquals(AppRoute.Agents, backFromScheduled.route)
        assertEquals(listOf(AppRoute.Chat, AppRoute.Settings), backFromScheduled.stack)
    }
}

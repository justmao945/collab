package app.collab

import org.junit.Assert.assertEquals
import org.junit.Test

class ChildTierModelRouteCodecTest {
    @Test
    fun encodeDecodeRoundTripsChildTierModelRoute() {
        val withoutNode = AppRoute.ChildAgentTierModel("small")
        assertEquals("settings:agents:children-model:small", RouteCodec.encode(withoutNode))
        assertEquals(withoutNode, RouteCodec.decode("settings:agents:children-model:small"))

        val withNode = AppRoute.ChildAgentTierModel("good", "node-2")
        assertEquals("settings:agents:children-model:node-2:good", RouteCodec.encode(withNode))
        assertEquals(withNode, RouteCodec.decode(RouteCodec.encode(withNode)))
    }

    @Test
    fun childTierModelRouteDoesNotCollideWithChildAgentDetailOrGroup() {
        assertEquals(AppRoute.ChildAgentDetail("small"), RouteCodec.decode("settings:agents:children:small"))
        assertEquals(
            AppRoute.ChildAgentGroup("builtin", "node-2"),
            RouteCodec.decode("settings:agents:children:group:node-2:builtin"),
        )
        assertEquals(
            AppRoute.ChildAgentTierModel("slow", "node-2"),
            RouteCodec.decode("settings:agents:children-model:node-2:slow"),
        )
    }

    @Test
    fun parentMapsTierModelPickerBackToBuiltinDetail() {
        assertEquals(
            AppRoute.ChildAgentDetail("small", "node-2"),
            RouteCodec.parent(AppRoute.ChildAgentTierModel("small", "node-2")),
        )
        assertEquals(
            AppRoute.ChildAgentDetail("slow"),
            RouteCodec.parent(AppRoute.ChildAgentTierModel("slow")),
        )
    }

    @Test
    fun backStackUnwindsTierModelPickerToDetailThenGroup() {
        var stack = RouteStack.push(emptyList(), AppRoute.Chat, AppRoute.Settings)
        stack = RouteStack.push(stack, AppRoute.Settings, AppRoute.Agents)
        stack = RouteStack.push(stack, AppRoute.Agents, AppRoute.ChildAgents)
        stack = RouteStack.push(stack, AppRoute.ChildAgents, AppRoute.ChildAgentGroup("builtin", "node-1"))
        val detail = AppRoute.ChildAgentDetail("small", "node-1")
        stack = RouteStack.push(stack, AppRoute.ChildAgentGroup("builtin", "node-1"), detail)
        val picker = AppRoute.ChildAgentTierModel("small", "node-1")
        stack = RouteStack.push(stack, detail, picker)
        assertEquals(detail, stack.last())

        val backToDetail = RouteStack.pop(stack, picker)
        assertEquals(detail, backToDetail.route)
        val backToGroup = RouteStack.pop(backToDetail.stack, backToDetail.route)
        assertEquals(AppRoute.ChildAgentGroup("builtin", "node-1"), backToGroup.route)
    }
}

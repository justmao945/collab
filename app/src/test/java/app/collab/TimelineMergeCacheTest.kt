package app.collab

import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.mutableStateOf
import app.collab.db.TimelineMessageEntity
import app.collab.director.DirectorPhase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class TimelineMergeCacheTest {
    private val user = TimelineMessageEntity(
        id = "u1", role = "user", content = "question", createdAt = 1, status = "complete",
    )
    private val reply = TimelineMessageEntity(
        id = "a1", role = "assistant", content = "first answer", createdAt = 2, status = "complete",
    )

    @Test
    fun streamingDeltaLeavesMessageReadsAndSiblingRowsStable() {
        val messagesState = mutableStateOf(listOf(user, reply))
        val streamingState = mutableStateOf("")
        val activeId = "assistant:p1:0"
        val cache = TimelineMergeCache()
        val timelineState = derivedStateOf {
            cache.merge(
                messages = messagesState.value,
                streamingText = streamingState.value,
                directorActive = true,
                directorPhase = DirectorPhase.RESPONDING,
                activeAssistantId = activeId,
            )
        }
        val first = timelineState.value
        assertEquals(3, first.size)
        val persistedIdentity = messagesState.value
        assertSame(user, persistedIdentity[0])

        streamingState.value = "Partial"
        val second = timelineState.value
        streamingState.value = "Partial answer"
        val third = timelineState.value

        assertSame("messages read identity must not change on a delta", persistedIdentity, messagesState.value)
        assertSame("first sibling row keeps identity", first[0], second[0])
        assertSame(first[0], third[0])
        assertSame("second sibling row keeps identity", first[1], second[1])
        assertSame(first[1], third[1])
        assertEquals("Partial answer", third.last().content)
        assertTrue(third.last().streaming)
        assertNotSame(second.last(), third.last())
    }

    @Test
    fun persistedOnlyTimelineKeepsBaseListIdentity() {
        val messages = listOf(user, reply)
        val cache = TimelineMergeCache()
        val first = cache.merge(messages, streamingText = "")
        val second = cache.merge(messages, streamingText = "   ")

        assertEquals(2, first.size)
        assertSame(first, second)
        assertTrue(first.none { it.streaming })
    }
}

package ai.strawberry.ui.chat

import ai.strawberry.store.AgentStore
import ai.strawberry.store.AgentThread
import ai.strawberry.store.ChatStore
import ai.strawberry.store.ThreadKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ChatMetadataTest {

    @Test
    fun `direct and group metadata expose avatars and speaker visuals`() {
        val app = RuntimeEnvironment.getApplication()
        app.deleteDatabase("strawberry.db")
        val agents = AgentStore(app)
        val store = ChatStore(app)
        val calendar = agents.create(
            name = "Calendar",
            description = "Events.",
            instructions = "Track exams.",
            avatarEmoji = "🗓️",
            avatarColor = "#4F8A8B",
            avatarPath = "/tmp/calendar.png",
        )
        val study = agents.create(
            name = "Study",
            description = "Quizzes.",
            instructions = "Track quizzes.",
            avatarEmoji = "📚",
            avatarColor = "#D95D6E",
        )
        val group = store.createGroupThread(listOf(calendar.id, study.id), "Semester")
        val metadata = ThreadMetadata(store, agents) { "model-a" }

        val mainMeta = metadata.forThread(store.mainThread(calendar.id))
        assertEquals(calendar.id, mainMeta.agentId)
        assertEquals("Calendar", mainMeta.agentName)
        assertEquals("🗓️", mainMeta.agentEmoji)
        assertEquals("#4F8A8B", mainMeta.agentColor)
        assertEquals("/tmp/calendar.png", mainMeta.agentAvatarPath)
        assertEquals("📚", mainMeta.speakerVisuals[study.id]?.emoji)

        val groupMeta = metadata.forThread(group)
        assertEquals(ThreadKind.GROUP, group.kind)
        assertEquals(listOf("Calendar", "Study"), groupMeta.groupMembers.map { it.name })
        assertEquals(listOf("🗓️", "📚"), groupMeta.groupMembers.map { it.emoji })
        assertEquals(listOf("#4F8A8B", "#D95D6E"), groupMeta.groupMembers.map { it.color })
        assertEquals("Semester", groupMeta.threadTitle)

        val emptyMeta = metadata.forThread(null)
        assertNull(emptyMeta.agentId)
        assertEquals("model-a", emptyMeta.modelId)
        assertEquals("Calendar", emptyMeta.speakerVisuals[calendar.id]?.name)
    }
}

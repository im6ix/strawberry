package ai.strawberry.store

import android.database.sqlite.SQLiteDatabase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AgentStoreTest {

    private val app get() = RuntimeEnvironment.getApplication()

    @Test
    fun `fresh database seeds permanent Strawberry with a main direct thread`() {
        app.deleteDatabase("strawberry.db")
        val agents = AgentStore(app)
        val threads = ChatStore(app)

        val strawberry = agents.strawberry()
        assertEquals("Strawberry", strawberry.name)
        assertTrue(strawberry.isSupervisor)
        assertTrue(strawberry.description.isNotBlank())
        assertTrue(strawberry.instructions.isNotBlank())

        val main = threads.mainThread(strawberry.id)
        assertEquals(ThreadKind.DIRECT, main.kind)
        assertEquals(strawberry.id, main.ownerAgentId)
        assertTrue(main.isMain)
        assertEquals("Strawberry", main.title)
        val defaultChat = threads.defaultChatSummary()
        assertNotNull(defaultChat)
        assertEquals(main.id, defaultChat!!.id)
        assertEquals("Strawberry", defaultChat.title)
        assertTrue(defaultChat.isMain)
        // Repeated opens/construction keep exactly one supervisor and one main thread.
        AgentStore(app).ensureSeeded()
        assertEquals(1, threads.threads().count { it.isMain && it.ownerAgentId == strawberry.id })
    }

    @Test
    fun `create derives avatar defaults and supports model override and provenance`() {
        app.deleteDatabase("strawberry.db")
        val agents = AgentStore(app)
        val creator = agents.strawberry()
        val created = agents.create(
            name = "University",
            description = "Checks the university portal.",
            instructions = "Check quizzes daily.",
            modelId = "glm-5.3",
            createdByAgentId = creator.id,
        )

        assertEquals("University", created.name)
        assertEquals("Checks the university portal.", created.description)
        assertEquals("Check quizzes daily.", created.instructions)
        assertTrue(created.avatarEmoji.isNotBlank())
        assertTrue(created.avatarColor.matches(Regex("#[0-9A-Fa-f]{6}")))
        assertEquals("glm-5.3", created.modelId)
        assertEquals(creator.id, created.createdByAgentId)
        assertTrue(!created.isSupervisor)
        assertEquals(created, agents.get(created.id))
        assertEquals(created, AgentStore(app).get(created.id))
    }

    @Test
    fun `create disambiguates duplicate agent names and still creates main threads`() {
        app.deleteDatabase("strawberry.db")
        val agents = AgentStore(app)
        val threads = ChatStore(app)

        val first = agents.create("Calendar", "Manages events.", "Track exams.")
        val second = agents.create("calendar", "Manages quizzes.", "Track quizzes.")

        assertEquals("Calendar", first.name)
        assertEquals("calendar 2", second.name)
        assertTrue(first.id != second.id)
        assertEquals(first.id, threads.mainThread(first.id).ownerAgentId)
        assertEquals(second.id, threads.mainThread(second.id).ownerAgentId)
        assertEquals("Calendar", agents.findByName("calendar")?.name)
    }

    @Test
    fun `v2 chats and messages migrate into Strawberry threads with assistant attribution`() {
        app.deleteDatabase("strawberry.db")
        val dbFile = app.getDatabasePath("strawberry.db")
        dbFile.parentFile?.mkdirs()
        SQLiteDatabase.openOrCreateDatabase(dbFile, null).use { v2 ->
            v2.execSQL("CREATE TABLE chats (id INTEGER PRIMARY KEY AUTOINCREMENT, created_at INTEGER NOT NULL)")
            v2.execSQL(
                "CREATE TABLE messages (" +
                    "id INTEGER PRIMARY KEY AUTOINCREMENT, chat_id INTEGER NOT NULL, role TEXT NOT NULL, " +
                    "content TEXT NOT NULL, attachment_path TEXT, attachment_mime TEXT)",
            )
            v2.execSQL("INSERT INTO chats (id, created_at) VALUES (7, 1000)")
            v2.execSQL("INSERT INTO chats (id, created_at) VALUES (9, 2000)")
            v2.execSQL("INSERT INTO messages (id, chat_id, role, content) VALUES (1, 7, 'user', 'first question')")
            v2.execSQL("INSERT INTO messages (id, chat_id, role, content) VALUES (2, 7, 'assistant', 'first answer')")
            v2.execSQL("INSERT INTO messages (id, chat_id, role, content) VALUES (3, 9, 'user', 'other question')")
            v2.execSQL(
                "INSERT INTO messages (id, chat_id, role, content, attachment_path, attachment_mime) " +
                    "VALUES (4, 9, 'user', 'photo', '/tmp/x.jpg', 'image/jpeg')",
            )
            v2.version = 2
        }

        val agents = AgentStore(app)
        val threads = ChatStore(app)
        val strawberry = agents.strawberry()

        val old = threads.thread(7L)
        assertNotNull(old)
        assertEquals(ThreadKind.DIRECT, old!!.kind)
        assertEquals(strawberry.id, old.ownerAgentId)
        assertTrue(!old.isMain)
        assertEquals("first question", old.title)
        assertEquals(listOf(strawberry.id), threads.threads().filter { it.ownerAgentId == strawberry.id && it.isMain }.map { it.ownerAgentId })

        val messages = threads.messages(7L)
        assertEquals(listOf("first question", "first answer"), messages.map { it.content })
        assertNull(messages[0].senderAgentId)
        assertEquals(strawberry.id, messages[1].senderAgentId)
        assertEquals(listOf(strawberry.id), threads.threads().filter { it.id == 7L }.map { it.ownerAgentId })

        val other = threads.messages(9L)
        assertEquals("/tmp/x.jpg", other[1].attachmentPath)
        assertTrue(threads.threads().any { it.id == 7L } && threads.threads().any { it.id == 9L })
        // Legacy ids stay intact so schedules pointing at chat 7/9 remain valid.
        assertEquals("first question", threads.summaries().first { it.id == 7L }.title)
    }

    @Test
    fun `extra direct threads share the owner agent but keep separate transcripts`() {
        app.deleteDatabase("strawberry.db")
        val agents = AgentStore(app)
        val threads = ChatStore(app)
        val agent = agents.create("Calendar", "Manages events.", "Track exams.")
        val main = threads.mainThread(agent.id)
        val extra = threads.newThread(agent.id)

        assertTrue(main.isMain)
        assertTrue(!extra.isMain)
        assertEquals(agent.id, main.ownerAgentId)
        assertEquals(agent.id, extra.ownerAgentId)
        assertTrue(main.id != extra.id)

        threads.saveAgentMessage(main.id, agent.id, "assistant", "in main")
        threads.saveAgentMessage(extra.id, agent.id, "assistant", "in extra")
        assertEquals(listOf("in main"), threads.messages(main.id).map { it.content })
        assertEquals(listOf("in extra"), threads.messages(extra.id).map { it.content })
        assertEquals(listOf("in extra"), threads.messages(extra.id).map { it.content })
    }

    @Test
    fun `strawberry default chat keeps its title in history after messages`() {
        app.deleteDatabase("strawberry.db")
        val agents = AgentStore(app)
        val threads = ChatStore(app)
        val strawberry = agents.strawberry()
        val main = threads.mainThread(strawberry.id)

        threads.saveMessage(main.id, "user", "hello Strawberry")
        threads.saveAgentMessage(main.id, strawberry.id, "assistant", "Hello back.")

        val summary = threads.summaries().single { it.id == main.id }
        assertEquals("Strawberry", summary.title)
        assertEquals("Hello back.", summary.preview)
        assertEquals(strawberry.id, summary.ownerAgentId)
        assertTrue(summary.isMain)
    }

    @Test
    fun `group thread stores membership and title from members`() {
        app.deleteDatabase("strawberry.db")
        val agents = AgentStore(app)
        val threads = ChatStore(app)
        val a = agents.create("Study", "Quizzes.", "Track quizzes.")
        val b = agents.create("Calendar", "Events.", "Track events.")
        val group = threads.createGroupThread(listOf(a.id, b.id), title = "Semester")

        assertEquals(ThreadKind.GROUP, group.kind)
        assertEquals("Semester", group.title)
        assertNull(group.ownerAgentId)
        assertEquals(listOf(a.id, b.id), threads.members(group.id))
        val groupSummary = threads.summaries().single { it.id == group.id }
        assertEquals(listOf(a.id, b.id), groupSummary.memberIds)
        assertEquals(listOf("Study", "Calendar"), groupSummary.memberNames)
        assertTrue(threads.isMember(group.id, a.id))
        assertTrue(threads.threads().any { it.ownerAgentId == a.id && it.isMain })
        assertTrue(threads.summaries().any { it.id == group.id && it.title == "Semester" })
        threads.saveMessage(group.id, "user", "what is up?")
        assertEquals("Semester", threads.summaries().single { it.id == group.id }.title)

        threads.removeMember(group.id, a.id)
        assertEquals(listOf(b.id), threads.members(group.id))
        assertTrue(threads.threadsForAgent(a.id).none { it.id == group.id })
        assertTrue(threads.threadsForAgent(b.id).any { it.id == group.id })

        val auto = threads.createGroupThread(listOf(a.id, b.id), title = "")
        assertEquals("Study, Calendar", auto.title)
    }
}

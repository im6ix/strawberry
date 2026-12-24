package ai.strawberry.memory

import ai.strawberry.agent.ScriptedModel
import ai.strawberry.net.ChatModel
import ai.strawberry.net.ChatRequest
import ai.strawberry.net.ChatResult
import ai.strawberry.net.StreamEvent
import ai.strawberry.store.AgentStore
import ai.strawberry.store.MemoryScope
import ai.strawberry.store.MemorySource
import ai.strawberry.store.MemoryStore
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class MemorySweeperTest {

    private lateinit var agents: AgentStore
    private lateinit var memories: MemoryStore

    @Before
    fun setUp() {
        val app = RuntimeEnvironment.getApplication()
        app.deleteDatabase("strawberry.db")
        agents = AgentStore(app)
        memories = MemoryStore(app)
    }

    private fun sweeper(model: ChatModel?) = MemorySweeper(
        memories = memories,
        agents = agents,
        modelProvider = { model },
        defaultModel = { "sweep-model" },
        now = { 1_000L },
    )

    @Test
    fun `sweep updates per-agent memory then merges shared memory and consumes notes only on success`() = runBlocking {
        val strawberry = agents.strawberry()
        val calendar = agents.create("Calendar", "Manages events.", "Track exams.")
        val university = agents.create("University", "Checks portal.", "Watch quizzes.")
        memories.remember(MemoryScope.SHARED, null, "Favorite color is red.", now = 10)
        memories.remember(MemoryScope.AGENT, calendar.id, "Old calendar rule.", now = 11)
        val c1 = memories.addNote(calendar.id, 1L, "User exams are red and quizzes green.", now = 20)!!
        val u1 = memories.addNote(university.id, 2L, "User lives in Berlin.", now = 21)!!
        val s1 = memories.addNote(strawberry.id, 3L, "User prefers short replies.", now = 22)!!

        val model = ScriptedModel(
            ScriptedModel.Step.Answer(
                """{"shared":["User lives in Berlin."],"agent_memory":["Old calendar rule.","Exams red; quizzes green."]}""",
            ),
            ScriptedModel.Step.Answer(
                """{"shared":["User lives in Berlin."],"agent_memory":[]}""",
            ),
            ScriptedModel.Step.Answer(
                """{"shared":["User prefers short replies."],"agent_memory":[]}""",
            ),
            ScriptedModel.Step.Answer(
                """{"shared":["Favorite color is red.","User lives in Berlin.","User prefers short replies."]}""",
            ),
        )

        val result = sweeper(model).sweep()

        assertTrue(result is MemorySweepResult.Completed)
        val completed = result as MemorySweepResult.Completed
        assertEquals(3, completed.notesConsumed)
        assertEquals(3, completed.agentsProcessed)
        assertTrue(memories.pendingNotes().isEmpty())
        assertEquals(
            setOf("Old calendar rule.", "Exams red; quizzes green."),
            memories.agentEntries(calendar.id).map { it.text }.toSet(),
        )
        assertEquals(MemorySource.SWEEP, memories.agentEntries(calendar.id).first { it.text == "Exams red; quizzes green." }.source)
        assertTrue(memories.agentEntries(university.id).isEmpty())
        assertEquals(
            listOf("Favorite color is red.", "User lives in Berlin.", "User prefers short replies."),
            memories.sharedEntries().map { it.text },
        )

        assertEquals(4, model.requests.size)
        val calendarAsk = model.requests[0].messages.last().content
        assertTrue(calendarAsk.contains("Calendar"))
        assertTrue(calendarAsk.contains("Old calendar rule."))
        assertTrue(calendarAsk.contains("User exams are red and quizzes green."))
        val sharedMerge = model.requests[3].messages.last().content
        assertTrue(sharedMerge.contains("Favorite color is red."))
        assertTrue(sharedMerge.contains("User lives in Berlin."))
        assertTrue(sharedMerge.contains("User prefers short replies."))
        assertTrue(model.requests.all { it.model == "sweep-model" && it.tools.length() == 0 })

        // Notes already consumed are not swept again.
        assertTrue(sweeper(ScriptedModel()).sweep() is MemorySweepResult.NoPending)
    }

    @Test
    fun `explicit writes during a sweep survive apply without losing pending notes`() = runBlocking {
        val calendar = agents.create("Calendar", "Manages events.", "Track exams.")
        memories.remember(MemoryScope.SHARED, null, "Old shared fact.", now = 10)
        memories.addNote(calendar.id, 1L, "Learning.", now = 20)
        val raceModel = object : ChatModel {
            var calls = 0

            override suspend fun streamChat(req: ChatRequest, onEvent: (StreamEvent) -> Unit): ChatResult {
                calls++
                return if (calls == 1) {
                    memories.remember(MemoryScope.SHARED, null, "Remembered mid-sweep.", now = 1_500)
                    ChatResult("""{"shared":[],"agent_memory":[]}""", emptyList())
                } else {
                    ChatResult("""{"shared":[]}""", emptyList())
                }
            }
        }

        val result = sweeper(raceModel).sweep()

        assertTrue(result is MemorySweepResult.Completed)
        assertTrue(memories.pendingNotes().isEmpty())
        assertEquals(listOf("Remembered mid-sweep."), memories.sharedEntries().map { it.text })
    }

    @Test
    fun `failed agent pass leaves notes pending and memory untouched`() = runBlocking {
        val calendar = agents.create("Calendar", "Manages events.", "Track exams.")
        memories.remember(MemoryScope.SHARED, null, "Keep me.", now = 10)
        memories.remember(MemoryScope.AGENT, calendar.id, "Keep rule.", now = 11)
        memories.addNote(calendar.id, 1L, "New fact.", now = 20)

        val failed = MemorySweeper(
            memories = memories,
            agents = agents,
            modelProvider = { ScriptedModel(ScriptedModel.Step.Fail(IllegalStateException("offline"))) },
            defaultModel = { "sweep-model" },
            now = { 1_000L },
        ).sweep()

        assertTrue(failed is MemorySweepResult.Failed)
        assertEquals(1, memories.pendingNotes().size)
        assertEquals(listOf("Keep me."), memories.sharedEntries().map { it.text })
        assertEquals(listOf("Keep rule."), memories.agentEntries(calendar.id).map { it.text })
    }

    @Test
    fun `failed shared merge leaves earlier agent pass unwritten and notes pending`() = runBlocking {
        val calendar = agents.create("Calendar", "Manages events.", "Track exams.")
        memories.remember(MemoryScope.AGENT, calendar.id, "Keep rule.", now = 11)
        memories.addNote(calendar.id, 1L, "Exam rule.", now = 20)
        val model = ScriptedModel(
            ScriptedModel.Step.Answer(
                """{"shared":["User likes tea."],"agent_memory":["Updated rule."]}""",
            ),
            ScriptedModel.Step.Answer("not json at all"),
        )

        val result = sweeper(model).sweep()

        assertTrue(result is MemorySweepResult.Failed)
        assertEquals(1, memories.pendingNotes().size)
        assertEquals(listOf("Keep rule."), memories.agentEntries(calendar.id).map { it.text })
        assertTrue(memories.sharedEntries().isEmpty())
    }

    @Test
    fun `no api key fails without consuming notes`() = runBlocking {
        val calendar = agents.create("Calendar", "Manages events.", "Track exams.")
        memories.addNote(calendar.id, 1L, "Durable fact.", now = 20)
        val result = sweeper(null).sweep()
        assertTrue(result is MemorySweepResult.Failed)
        assertFalse(memories.pendingNotes().isEmpty())
        assertNull(memories.pendingNotes().first().consumedAt)
    }
}

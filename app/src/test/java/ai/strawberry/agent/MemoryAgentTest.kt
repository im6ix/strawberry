package ai.strawberry.agent

import ai.strawberry.memory.LearningNoteExtractor
import ai.strawberry.store.AgentStore
import ai.strawberry.store.ChatStore
import ai.strawberry.store.MemoryScope
import ai.strawberry.store.MemoryStore
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class MemoryAgentTest {

    private lateinit var agents: AgentStore
    private lateinit var store: ChatStore
    private lateinit var memories: MemoryStore
    private val clock: Clock = Clock.fixed(Instant.parse("2026-12-23T09:30:00Z"), ZoneOffset.UTC)

    @Before
    fun setUp() {
        val app = RuntimeEnvironment.getApplication()
        app.deleteDatabase("strawberry.db")
        agents = AgentStore(app)
        store = ChatStore(app)
        memories = MemoryStore(app)
    }

    private fun runner(model: ScriptedModel, extractor: LearningNoteExtractor? = null) = TurnChainRunner(
        store = store,
        agents = agents,
        client = model,
        defaultModel = { "model-a" },
        memoryStore = memories,
        learningExtractor = extractor,
        clock = clock,
        zone = ZoneOffset.UTC,
    )

    @Test
    fun `prompt injects shared and own memory only and includes remember guidance`() = runBlocking {
        val calendar = agents.create("Calendar", "Manages events.", "Track exams.")
        val university = agents.create("University", "Checks portal.", "Watch quizzes.")
        memories.remember(MemoryScope.SHARED, null, "My favorite color is red.", now = 1)
        memories.remember(MemoryScope.AGENT, calendar.id, "Exams are red; quizzes are green.", now = 2)
        memories.remember(MemoryScope.AGENT, university.id, "Portal password hint is in notes.", now = 3)
        val calendarModel = ScriptedModel(ScriptedModel.Step.Answer("Done."))
        val universityModel = ScriptedModel(ScriptedModel.Step.Answer("Done."))

        runner(calendarModel).run(store.mainThread(calendar.id).id, "plan my week")
        runner(universityModel).run(store.mainThread(university.id).id, "check portal")

        val calendarSystem = calendarModel.requests.single().messages.first().content
        assertTrue(calendarSystem.contains("My favorite color is red."))
        assertTrue(calendarSystem.contains("Exams are red; quizzes are green."))
        assertFalse(calendarSystem.contains("Portal password hint"))
        assertTrue(calendarSystem.contains("remember(scope, text)"))
        assertTrue(calendarSystem.contains("shared"))
        assertTrue(calendarSystem.contains("own"))
        val calendarTools = (0 until calendarModel.requests.single().tools.length()).map {
            calendarModel.requests.single().tools.getJSONObject(it).getJSONObject("function").getString("name")
        }
        assertTrue(calendarTools.contains("remember"))

        val universitySystem = universityModel.requests.single().messages.first().content
        assertTrue(universitySystem.contains("My favorite color is red."))
        assertTrue(universitySystem.contains("Portal password hint is in notes."))
        assertFalse(universitySystem.contains("Exams are red; quizzes are green."))
    }

    @Test
    fun `remember tool writes shared or own memory immediately without approval`() = runBlocking {
        val calendar = agents.create("Calendar", "Manages events.", "Track exams.")
        val thread = store.mainThread(calendar.id).id
        val model = ScriptedModel(
            ScriptedModel.Step.Tool(
                "remember",
                JSONObject().put("scope", "shared").put("text", "My favorite color is red."),
                id = "call_1",
            ),
            ScriptedModel.Step.Tool(
                "remember",
                JSONObject().put("scope", "agent").put("text", "Exams are red; quizzes are green."),
                id = "call_2",
            ),
            ScriptedModel.Step.Answer("I'll remember that."),
        )

        val result = runner(model).run(thread, "My favorite color is red; mark exams red and quizzes green.")

        assertEquals("I'll remember that.", result.answers.single().content)
        assertEquals(listOf("My favorite color is red."), memories.sharedEntries().map { it.text })
        assertEquals(
            listOf("Exams are red; quizzes are green."),
            memories.agentEntries(calendar.id).map { it.text },
        )
        val acceptedShared = JSONObject(model.requests[1].messages.last().content)
        assertTrue(acceptedShared.optBoolean("ok", true))
        val acceptedOwn = JSONObject(model.requests[2].messages.last().content)
        assertTrue(acceptedOwn.optBoolean("ok", true))
        assertEquals(3, model.requests.size)
    }

    @Test
    fun `post-run extraction records notes after chat and delegated runs and never breaks on failure`() = runBlocking {
        val lead = agents.create("Lead", "Coordinates.", "Lead work.")
        val helper = agents.create("Helper", "Helps.", "Helper work.")
        val thread = store.mainThread(lead.id).id
        val model = ScriptedModel(
            ScriptedModel.Step.Tool(
                "delegate",
                JSONObject().put("agent", "Helper").put("task", "Check dates"),
                id = "call_1",
            ),
            ScriptedModel.Step.Answer("Dates are Friday."),
            ScriptedModel.Step.Answer("""{"notes":["Exam dates are Friday."]}"""),
            ScriptedModel.Step.Answer("Done checking."),
            ScriptedModel.Step.Answer("""{"notes":["User prefers concise updates."]}"""),
        )
        val extractor = LearningNoteExtractor(
            client = model,
            modelId = { "extract-model" },
            memoryStore = memories,
            clock = { 900L },
        )

        runner(model, extractor).run(thread, "Check my exam dates")

        val notes = memories.pendingNotes()
        assertEquals(listOf("Exam dates are Friday.", "User prefers concise updates."), notes.map { it.text })
        assertEquals(listOf(helper.id, lead.id), notes.map { it.agentId })
        assertEquals(listOf(thread, thread), notes.map { it.threadId })

        // Extraction errors are swallowed by the runner.
        val failing = ScriptedModel(
            ScriptedModel.Step.Answer("Answer is fine."),
            ScriptedModel.Step.Fail(RuntimeException("extract failed")),
        )
        val failingExtractor = LearningNoteExtractor(
            client = failing,
            modelId = { "extract-model" },
            memoryStore = memories,
            clock = { 901L },
        )
        val secondThread = store.mainThread(lead.id).id
        val result = runner(failing, failingExtractor).run(secondThread, "hello")
        assertEquals("Answer is fine.", result.answers.single().content)
        assertTrue(memories.pendingNotes().none { it.text == "Answer is fine." })
    }
}

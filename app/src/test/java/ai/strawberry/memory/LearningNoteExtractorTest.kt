package ai.strawberry.memory

import ai.strawberry.agent.ScriptedModel
import ai.strawberry.store.AgentStore
import ai.strawberry.store.MemoryStore
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class LearningNoteExtractorTest {

    private lateinit var agents: AgentStore
    private lateinit var memories: MemoryStore

    @Before
    fun setUp() {
        val app = RuntimeEnvironment.getApplication()
        app.deleteDatabase("strawberry.db")
        agents = AgentStore(app)
        memories = MemoryStore(app)
    }

    @Test
    fun `extractor writes bounded deduped notes attributed to agent and thread`() = runBlocking {
        val calendar = agents.create("Calendar", "Manages events.", "Track exams.")
        val model = ScriptedModel(
            ScriptedModel.Step.Answer(
                """{"notes":["User's favorite color is red.","Exams should be red.","User's favorite color is red.",""]}""",
            ),
        )
        val extractor = LearningNoteExtractor(
            client = model,
            modelId = { "extract-model" },
            memoryStore = memories,
            clock = { 777L },
        )

        val written = extractor.extractAndStore(
            agent = calendar,
            threadId = 42L,
            transcript = "User: remember my favorite color is red\nCalendar: Noted.",
        )

        assertEquals(2, written.size)
        val notes = memories.pendingNotes()
        assertEquals(listOf("User's favorite color is red.", "Exams should be red."), notes.map { it.text })
        assertTrue(notes.all { it.agentId == calendar.id && it.threadId == 42L && it.createdAt == 777L })
        assertEquals("extract-model", model.requests.single().model)
        val prompt = model.requests.single().messages.last().content
        assertTrue(prompt.contains("Calendar"))
        assertTrue(prompt.contains("favorite color is red"))
        assertTrue(prompt.contains("Calendar: Noted."))
    }

    @Test
    fun `extractor failure writes nothing and never throws`() = runBlocking {
        val calendar = agents.create("Calendar", "Manages events.", "Track exams.")
        val extractor = LearningNoteExtractor(
            client = ScriptedModel(ScriptedModel.Step.Fail(RuntimeException("network down"))),
            modelId = { "extract-model" },
            memoryStore = memories,
        )

        val written = extractor.extractAndStore(calendar, 1L, "User: hi\nCalendar: hello")

        assertTrue(written.isEmpty())
        assertTrue(memories.pendingNotes().isEmpty())
    }

    @Test
    fun `extractor treats invalid json as no notes`() = runBlocking {
        val calendar = agents.create("Calendar", "Manages events.", "Track exams.")
        val extractor = LearningNoteExtractor(
            client = ScriptedModel(ScriptedModel.Step.Answer("no json here")),
            modelId = { "extract-model" },
            memoryStore = memories,
        )

        assertTrue(extractor.extractAndStore(calendar, 1L, "User: hi\nCalendar: hello").isEmpty())
        assertTrue(memories.pendingNotes().isEmpty())
    }
}

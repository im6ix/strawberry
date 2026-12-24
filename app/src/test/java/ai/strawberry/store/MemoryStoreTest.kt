package ai.strawberry.store

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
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
class MemoryStoreTest {

    private lateinit var app: android.app.Application
    private lateinit var agents: AgentStore
    private lateinit var memories: MemoryStore

    @Before
    fun setUp() {
        app = RuntimeEnvironment.getApplication()
        app.deleteDatabase("strawberry.db")
        agents = AgentStore(app)
        memories = MemoryStore(app)
    }

    @Test
    fun `remember stores shared and per-agent entries with dedupe isolation and edit delete`() {
        val calendar = agents.create("Calendar", "Events.", "Track exams.")
        val shared = memories.remember(MemoryScope.SHARED, calendar.id, "My favorite color is red.", now = 100)
        assertNotNull(shared)
        val duplicate = memories.remember(MemoryScope.SHARED, calendar.id, "  My favorite color is red.  ", now = 200)
        assertEquals(shared!!.id, duplicate!!.id)
        assertEquals(MemorySource.EXPLICIT, shared.source)
        assertNull(shared.agentId)
        assertEquals(100L, shared.createdAt)

        val own = memories.remember(MemoryScope.AGENT, calendar.id, "Exams are red; quizzes are green.", now = 110)!!
        assertEquals(MemoryScope.AGENT, own.scope)
        assertEquals(calendar.id, own.agentId)

        assertEquals(listOf("My favorite color is red."), memories.sharedEntries().map { it.text })
        assertEquals(listOf("Exams are red; quizzes are green."), memories.agentEntries(calendar.id).map { it.text })
        assertTrue(memories.agentEntries(999L).isEmpty())

        val edited = memories.update(own.id, "Exams red; quizzes green.", now = 300)!!
        assertEquals("Exams red; quizzes green.", edited.text)
        assertEquals(300L, edited.updatedAt)
        assertEquals(MemorySource.EXPLICIT, edited.source)

        assertTrue(memories.delete(edited.id))
        assertTrue(memories.agentEntries(calendar.id).isEmpty())
    }

    @Test
    fun `blank remember and agent scope without a valid agent are rejected`() {
        assertNull(memories.remember(MemoryScope.SHARED, null, "   ", now = 1))
        assertNull(memories.remember(MemoryScope.AGENT, 999L, "rule", now = 1))
        assertNull(memories.update(12345L, "x", now = 1))
        assertTrue(memories.delete(12345L).not())
    }

    @Test
    fun `applySweep preserves explicit entries updated after snapshot`() {
        val calendar = agents.create("Calendar", "Events.", "Track exams.")
        val staleShared = memories.remember(MemoryScope.SHARED, null, "Old shared.", now = 100)!!
        val freshShared = memories.remember(MemoryScope.SHARED, null, "Fresh shared.", now = 1_500)!!
        val staleRule = memories.remember(MemoryScope.AGENT, calendar.id, "Old rule.", now = 100)!!
        val editedRule = memories.remember(MemoryScope.AGENT, calendar.id, "Ante rule.", now = 100)!!
        val freshRule = memories.remember(MemoryScope.AGENT, calendar.id, "Fresh rule.", now = 1_500)!!
        memories.update(editedRule.id, "Edited rule.", now = 1_600)

        memories.applySweep(
            agentMemories = mapOf(calendar.id to listOf("Curated rule.", "FRESH RULE.")),
            shared = listOf("Curated shared."),
            consumedNoteIds = emptyList(),
            now = 2_000,
            snapshotAt = 1_000,
        )

        val shared = memories.sharedEntries()
        assertEquals(setOf("Fresh shared.", "Curated shared."), shared.map { it.text }.toSet())
        assertNull(memories.entry(staleShared.id))
        assertEquals(freshShared.id, shared.first { it.text == "Fresh shared." }.id)
        assertEquals(MemorySource.EXPLICIT, shared.first { it.text == "Fresh shared." }.source)
        assertEquals(MemorySource.SWEEP, shared.first { it.text == "Curated shared." }.source)

        val own = memories.agentEntries(calendar.id)
        assertEquals(
            setOf("Edited rule.", "Fresh rule.", "Curated rule."),
            own.map { it.text }.toSet(),
        )
        assertNull(memories.entry(staleRule.id))
        assertEquals("Edited rule.", memories.entry(editedRule.id)?.text)
        val keptFresh = own.first { it.id == freshRule.id }
        assertEquals("Fresh rule.", keptFresh.text)
        assertEquals(1_500L, keptFresh.updatedAt)
        assertEquals(MemorySource.SWEEP, own.first { it.text == "Curated rule." }.source)
    }

    @Test
    fun `learning notes stay pending until sweep applies memory transactionally`() {
        val calendar = agents.create("Calendar", "Events.", "Track exams.")
        memories.remember(MemoryScope.SHARED, calendar.id, "Favorite color is red.", now = 10)
        val oldRule = memories.remember(MemoryScope.AGENT, calendar.id, "Old rule.", now = 11)!!

        val n1 = memories.addNote(calendar.id, 7L, "User said they live in Berlin.", now = 100)!!
        val n2 = memories.addNote(calendar.id, 7L, "Calendar should mark exams red.", now = 101)!!
        val n3 = memories.addNote(calendar.id, null, "   ", now = 102)
        assertNull(n3)

        val pending = memories.pendingNotes()
        assertEquals(listOf(n1, n2), pending.map { it.id })
        assertEquals(listOf(calendar.id), memories.pendingAgentIds())
        assertNull(pending.first().consumedAt)

        memories.applySweep(
            agentMemories = mapOf(calendar.id to listOf("Old rule.", "Exams red, quizzes green.")),
            shared = listOf("Favorite color is red.", "Lives in Berlin."),
            consumedNoteIds = listOf(n1, n2),
            now = 500,
        )

        assertTrue(memories.pendingNotes().isEmpty())
        val shared = memories.sharedEntries()
        assertEquals(setOf("Favorite color is red.", "Lives in Berlin."), shared.map { it.text }.toSet())
        // Unchanged explicit entries keep their original source and id.
        assertEquals(MemorySource.EXPLICIT, shared.first { it.text == "Favorite color is red." }.source)
        assertEquals(MemorySource.SWEEP, shared.first { it.text == "Lives in Berlin." }.source)
        val own = memories.agentEntries(calendar.id)
        assertEquals(setOf("Old rule.", "Exams red, quizzes green."), own.map { it.text }.toSet())
        assertEquals(oldRule.id, own.first { it.text == "Old rule." }.id)
        assertEquals(MemorySource.EXPLICIT, own.first { it.text == "Old rule." }.source)
        assertEquals(MemorySource.SWEEP, own.first { it.text == "Exams red, quizzes green." }.source)
        assertNotNull(memories.allNotes().first { it.id == n1 }.consumedAt)
    }
}

package ai.strawberry.ui.memory

import ai.strawberry.store.AgentStore
import ai.strawberry.store.MemoryScope
import ai.strawberry.store.MemorySource
import ai.strawberry.store.MemoryStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.After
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
class MemoryViewModelTest {

    private val app get() = RuntimeEnvironment.getApplication()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    private lateinit var agents: AgentStore
    private lateinit var memories: MemoryStore

    @Before
    fun setUp() {
        app.deleteDatabase("strawberry.db")
        agents = AgentStore(app)
        memories = MemoryStore(app)
    }

    @After
    fun tearDown() {
        scope.cancel()
    }

    @Test
    fun `loads shared and per agent memory groups`() {
        val calendar = agents.create("Calendar", "Events.", "Track events.")
        memories.remember(MemoryScope.SHARED, null, "Lives in Berlin.", MemorySource.EXPLICIT, now = 100)
        memories.remember(MemoryScope.AGENT, calendar.id, "Exams are red.", MemorySource.SWEEP, now = 110)
        val vm = MemoryViewModel(memories, agents, scope)

        val state = vm.state.value
        assertEquals(listOf("Lives in Berlin."), state.shared.map { it.text })
        assertEquals(MemorySource.EXPLICIT, state.shared.single().source)
        val calendarGroup = state.groups.single { it.agent.id == calendar.id }
        assertEquals(listOf("Exams are red."), calendarGroup.entries.map { it.text })
        assertEquals(MemorySource.SWEEP, calendarGroup.entries.single().source)
        assertTrue(state.groups.any { it.agent.isSupervisor && it.entries.isEmpty() })
    }

    @Test
    fun `edit and delete refresh entries and reject blank text`() {
        val calendar = agents.create("Calendar", "Events.", "Track events.")
        val entry = memories.remember(MemoryScope.AGENT, calendar.id, "Exams are red.", now = 100)!!
        val vm = MemoryViewModel(memories, agents, scope)

        assertTrue(vm.update(entry.id, "  Exams red; quizzes green.  "))
        assertEquals("Exams red; quizzes green.", memories.entry(entry.id)!!.text)
        assertEquals(
            listOf("Exams red; quizzes green."),
            vm.state.value.groups.single { it.agent.id == calendar.id }.entries.map { it.text },
        )
        assertFalse(vm.update(entry.id, "   "))
        assertEquals("Exams red; quizzes green.", memories.entry(entry.id)!!.text)

        assertTrue(vm.delete(entry.id))
        assertNull(memories.entry(entry.id))
        assertTrue(vm.state.value.groups.single { it.agent.id == calendar.id }.entries.isEmpty())
    }

    @Test
    fun `editing into a duplicate merges without leaving both rows`() {
        val first = memories.remember(MemoryScope.SHARED, null, "Lives in Berlin.", now = 100)!!
        val second = memories.remember(MemoryScope.SHARED, null, "Likes tea.", now = 110)!!
        val vm = MemoryViewModel(memories, agents, scope)

        assertTrue(vm.update(second.id, "lives in berlin."))
        val entries = vm.state.value.shared
        assertEquals(1, entries.size)
        assertEquals(first.id, entries.single().id)
        assertNull(memories.entry(second.id))
    }
}

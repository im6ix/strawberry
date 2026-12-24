package ai.strawberry.ui.agents

import ai.strawberry.store.AgentStore
import ai.strawberry.store.ChatStore
import ai.strawberry.store.ThreadKind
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
class GroupManagementViewModelTest {

    private val app get() = RuntimeEnvironment.getApplication()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    private lateinit var agents: AgentStore
    private lateinit var store: ChatStore

    @Before
    fun setUp() {
        app.deleteDatabase("strawberry.db")
        agents = AgentStore(app)
        store = ChatStore(app)
    }

    @After
    fun tearDown() {
        scope.cancel()
    }

    @Test
    fun `loads group title members and available agents`() {
        val calendar = agents.create("Calendar", "Events.", "Track events.")
        val study = agents.create("Study", "Quizzes.", "Track quizzes.")
        val university = agents.create("University", "Portal.", "Check portal.")
        val group = store.createGroupThread(listOf(calendar.id, study.id), "Semester")
        val vm = GroupManagementViewModel(group.id, store, agents, scope)

        val state = vm.state.value
        assertEquals(group.id, state.threadId)
        assertEquals("Semester", state.title)
        assertEquals(listOf("Calendar", "Study"), state.members.map { it.name })
        assertEquals(listOf("Strawberry", "University"), state.availableAgents.map { it.name }.sorted())
        assertNull(state.error)
    }

    @Test
    fun `title edits and membership changes persist and refresh`() {
        val calendar = agents.create("Calendar", "Events.", "Track events.")
        val study = agents.create("Study", "Quizzes.", "Track quizzes.")
        val university = agents.create("University", "Portal.", "Check portal.")
        val group = store.createGroupThread(listOf(calendar.id, study.id), "Semester")
        val vm = GroupManagementViewModel(group.id, store, agents, scope)

        assertTrue(vm.updateTitle("  Semester 2  "))
        assertEquals("Semester 2", store.thread(group.id)!!.title)

        assertTrue(vm.updateTitle("   "))
        assertEquals("Calendar, Study", store.thread(group.id)!!.title)

        assertTrue(vm.addMember(university.id))
        assertEquals(listOf(calendar.id, study.id, university.id), store.members(group.id))
        assertEquals(listOf("University"), vm.state.value.members.filter { it.id == university.id }.map { it.name })
        assertFalse(vm.addMember(university.id))

        assertTrue(vm.removeMember(calendar.id))
        assertEquals(listOf(study.id, university.id), store.members(group.id))
    }

    @Test
    fun `removing the last member is refused`() {
        val calendar = agents.create("Calendar", "Events.", "Track events.")
        val group = store.createGroupThread(listOf(calendar.id), "Solo")
        val vm = GroupManagementViewModel(group.id, store, agents, scope)

        assertFalse(vm.removeMember(calendar.id))
        assertEquals(listOf(calendar.id), store.members(group.id))
        assertTrue(vm.state.value.error?.contains("at least one member") == true)
        assertEquals(1, vm.state.value.members.size)
    }

    @Test
    fun `non-group thread reports missing group`() {
        val calendar = agents.create("Calendar", "Events.", "Track events.")
        val main = store.mainThread(calendar.id)
        val vm = GroupManagementViewModel(main.id, store, agents, scope)

        assertTrue(vm.state.value.missing)
        assertEquals(ThreadKind.GROUP, ThreadKind.GROUP)
        assertFalse(vm.addMember(calendar.id))
        assertFalse(vm.removeMember(calendar.id))
    }
}

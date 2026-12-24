package ai.strawberry.ui.agents

import ai.strawberry.store.AgentStore
import ai.strawberry.store.ChatStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
class AgentProfileViewModelTest {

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

    private fun viewModel(
        agentId: Long,
        onDelete: (Long) -> Boolean = { store.deleteAgent(it) },
    ) = AgentProfileViewModel(agentId, agents, store, scope, onDelete)

    @Test
    fun `profile loads identity and agent threads including main and groups`() {
        val calendar = agents.create(
            name = "Calendar",
            description = "Tracks events.",
            instructions = "Mark exams red.",
            avatarEmoji = "🗓️",
            avatarColor = "#4F8A8B",
            modelId = "model-b",
        )
        val study = agents.create("Study", "Quizzes.", "Track quizzes.")
        val main = store.mainThread(calendar.id)
        store.saveMessage(main.id, "user", "Check my exams")
        store.saveAgentMessage(main.id, calendar.id, "assistant", "Exam Friday.")
        val extra = store.newThread(calendar.id)
        store.saveMessage(extra.id, "user", "Extra question")
        val group = store.createGroupThread(listOf(calendar.id, study.id), "Semester")
        store.saveMessage(group.id, "user", "What is due?")
        store.saveAgentMessage(group.id, calendar.id, "assistant", "Quiz Monday.")

        val vm = viewModel(calendar.id)
        val state = vm.state.value

        assertEquals(calendar.id, state.agent?.id)
        assertEquals("Calendar", state.agent?.name)
        assertEquals("Tracks events.", state.agent?.description)
        assertEquals("Mark exams red.", state.agent?.instructions)
        assertEquals("🗓️", state.agent?.avatarEmoji)
        assertEquals("#4F8A8B", state.agent?.avatarColor)
        assertEquals("model-b", state.agent?.modelId)
        assertFalse(state.isSupervisor)

        assertTrue(state.threads.any { it.id == main.id && it.isMain && it.isDirect && it.title == "Check my exams" })
        assertTrue(state.threads.any { it.id == extra.id && it.isDirect && it.title == "Extra question" })
        val groupRow = state.threads.single { it.id == group.id }
        assertTrue(groupRow.isGroup)
        assertEquals("Semester", groupRow.title)
        assertEquals(listOf("Calendar", "Study"), groupRow.memberNames)
        assertEquals("Quiz Monday.", groupRow.preview)
    }

    @Test
    fun `saving edits updates the store and blank model returns to default`() {
        val agent = agents.create("Calendar", "Old description.", "Old instructions.")
        val vm = viewModel(agent.id)

        assertTrue(
            vm.save(
                name = "Study Planner",
                avatarEmoji = "📚",
                avatarColor = "#D95D6E",
                description = "Plans study sessions.",
                instructions = "Focus on exams.",
                modelId = "model-b",
            ),
        )
        val updated = agents.get(agent.id)!!
        assertEquals("Study Planner", updated.name)
        assertEquals("📚", updated.avatarEmoji)
        assertEquals("#D95D6E", updated.avatarColor)
        assertEquals("Plans study sessions.", updated.description)
        assertEquals("Focus on exams.", updated.instructions)
        assertEquals("model-b", updated.modelId)
        assertEquals("Study Planner", vm.state.value.agent?.name)

        assertTrue(
            vm.save(
                name = "Study Planner",
                avatarEmoji = "📚",
                avatarColor = "#D95D6E",
                description = "Plans study sessions.",
                instructions = "Focus on exams.",
                modelId = "",
            ),
        )
        assertNull(agents.get(agent.id)!!.modelId)
        assertFalse(
            vm.save("   ", "📚", "#D95D6E", "Description", "Instructions", null),
        )
    }

    @Test
    fun `deleting calls the cleanup boundary and Strawberry is refused`() {
        val strawberry = agents.strawberry()
        val strawberryVm = viewModel(strawberry.id)
        assertTrue(strawberryVm.state.value.isSupervisor)
        assertFalse(strawberryVm.delete())
        assertNotNull(agents.get(strawberry.id))
        assertTrue(strawberryVm.state.value.error?.contains("Strawberry") == true)

        val helper = agents.create("University", "Checks portal.", "Check daily.")
        var deletedId: Long? = null
        val vm = viewModel(helper.id) { id ->
            deletedId = id
            store.deleteAgent(id)
        }
        assertTrue(vm.delete())
        assertEquals(helper.id, deletedId)
        assertNull(agents.get(helper.id))
        assertTrue(vm.state.value.deleted)
    }
}

package ai.strawberry.ui.agents

import ai.strawberry.net.ModelCatalog
import ai.strawberry.net.ModelInfo
import ai.strawberry.store.AgentStore
import ai.strawberry.store.ChatStore
import ai.strawberry.ui.theme.StrawberryTheme
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w400dp-h830dp")
class AgentProfileScreenTest {

    @get:Rule val compose = createComposeRule()

    private val app get() = RuntimeEnvironment.getApplication()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    private lateinit var agents: AgentStore
    private lateinit var store: ChatStore

    @Before
    fun setUp() {
        app.deleteDatabase("strawberry.db")
        agents = AgentStore(app)
        store = ChatStore(app)
        ModelCatalog.update(
            listOf(
                ModelInfo("model-a", "Model A", 128_000, true),
                ModelInfo("model-b", "Model B", 128_000, true),
            ),
        )
    }

    @After
    fun tearDown() {
        scope.cancel()
        ModelCatalog.clear()
    }

    @Test
    fun `profile shows fields threads and edits agent values including model`() {
        val calendar = agents.create(
            name = "Calendar",
            description = "Tracks events.",
            instructions = "Mark exams red.",
            avatarEmoji = "🗓️",
            avatarColor = "#4F8A8B",
        )
        val main = store.mainThread(calendar.id)
        store.saveMessage(main.id, "user", "Check my exams")
        store.saveAgentMessage(main.id, calendar.id, "assistant", "Exam Friday.")
        var openedThread: Long? = null
        val vm = AgentProfileViewModel(calendar.id, agents, store, scope) { store.deleteAgent(it) }
        compose.setContent {
            StrawberryTheme {
                AgentProfileScreen(vm, onBack = {}, onOpenThread = { openedThread = it }, onDeleted = {})
            }
        }

        compose.onNodeWithText("Calendar").assertIsDisplayed()
        compose.onNodeWithText("Tracks events.").assertIsDisplayed()
        compose.onNodeWithText("Mark exams red.").assertIsDisplayed()
        compose.onNodeWithText("Uses default model").assertIsDisplayed()
        compose.onNodeWithText("Check my exams").assertIsDisplayed()
        compose.onNodeWithContentDescription("Open thread: Check my exams").performClick()
        assertEquals(main.id, openedThread)

        compose.onNodeWithContentDescription("Edit agent").performClick()
        compose.onNodeWithContentDescription("Agent name").performTextClearance()
        compose.onNodeWithContentDescription("Agent name").performTextInput("Study Planner")
        compose.onNodeWithContentDescription("Agent description").performTextClearance()
        compose.onNodeWithContentDescription("Agent description").performTextInput("Plans study sessions.")
        compose.onNodeWithContentDescription("Agent instructions").performTextClearance()
        compose.onNodeWithContentDescription("Agent instructions").performTextInput("Focus on exams.")
        compose.onNodeWithContentDescription("Emoji 📚").performClick()
        compose.onNodeWithContentDescription("Color #3A3A3A").performClick()
        compose.onNodeWithContentDescription("Agent model: Default").performClick()
        compose.onNodeWithText("Model B").performClick()
        compose.onNodeWithTag("agent-profile-list").performScrollToNode(hasText("Save"))
        compose.onNodeWithText("Save").performClick()

        val updated = agents.get(calendar.id)!!
        assertEquals("Study Planner", updated.name)
        assertEquals("Plans study sessions.", updated.description)
        assertEquals("Focus on exams.", updated.instructions)
        assertEquals("📚", updated.avatarEmoji)
        assertEquals("#3A3A3A", updated.avatarColor)
        assertEquals("model-b", updated.modelId)
        compose.onNodeWithText("Study Planner").assertIsDisplayed()
    }

    @Test
    fun `delete is guarded for Strawberry and confirmed for other agents`() {
        val strawberry = agents.strawberry()
        val strawberryVm = AgentProfileViewModel(strawberry.id, agents, store, scope) { store.deleteAgent(it) }
        var backs = 0
        compose.setContent {
            StrawberryTheme {
                AgentProfileScreen(strawberryVm, onBack = { backs++ }, onOpenThread = {}, onDeleted = {})
            }
        }

        compose.onNodeWithText("Built-in supervisor").assertIsDisplayed()
        compose.onNodeWithText("Strawberry can't be deleted.").assertIsDisplayed()
        compose.onNodeWithContentDescription("Delete agent").assertDoesNotExist()
        compose.onNodeWithContentDescription("Back").performClick()
        assertEquals(1, backs)
    }

    @Test
    fun `deleting another agent requires confirmation and reports success`() {
        val university = agents.create("University", "Checks portal.", "Check daily.")
        val vm = AgentProfileViewModel(university.id, agents, store, scope) { store.deleteAgent(it) }
        var deleted = 0
        compose.setContent {
            StrawberryTheme {
                AgentProfileScreen(vm, onBack = {}, onOpenThread = {}, onDeleted = { deleted++ })
            }
        }

        compose.onNodeWithContentDescription("Delete agent").performClick()
        compose.onNodeWithText("Delete University?").assertIsDisplayed()
        compose.onNodeWithText("Cancel").performClick()
        assertNotNull(agents.get(university.id))

        compose.onNodeWithContentDescription("Delete agent").performClick()
        compose.onNodeWithText("Delete").performClick()
        assertNull(agents.get(university.id))
        assertTrue(deleted == 1)
    }
}

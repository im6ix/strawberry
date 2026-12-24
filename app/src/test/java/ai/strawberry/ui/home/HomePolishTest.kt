package ai.strawberry.ui.home

import ai.strawberry.store.AgentStore
import ai.strawberry.store.ChatStore
import ai.strawberry.ui.theme.StrawberryTheme
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w400dp-h830dp")
class HomePolishTest {

    @get:Rule val compose = createComposeRule()

    private val app get() = RuntimeEnvironment.getApplication()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)

    @Before
    fun setUp() {
        app.deleteDatabase("strawberry.db")
        app.getSharedPreferences("strawberry", 0).edit().clear().commit()
    }

    @After
    fun tearDown() {
        scope.cancel()
    }

    private fun viewModel(store: ChatStore, agents: AgentStore): ChatsViewModel =
        ChatsViewModel(store, scope, app.getSharedPreferences("strawberry", 0), agents)

    @Test
    fun `home cards show agent and group identities with avatars and management actions`() {
        val agents = AgentStore(app)
        val store = ChatStore(app)
        val university = agents.create(
            name = "University",
            description = "Checks the portal.",
            instructions = "Check daily.",
            avatarEmoji = "🎓",
            avatarColor = "#123456",
        )
        val calendar = agents.create(
            name = "Calendar",
            description = "Tracks events.",
            instructions = "Track exams.",
            avatarEmoji = "🗓️",
            avatarColor = "#4F8A8B",
        )
        val direct = store.mainThread(university.id)
        store.saveMessage(direct.id, "user", "Check the uni portal daily")
        store.saveAgentMessage(direct.id, university.id, "assistant", "Checked: 2 new updates https://uni.example https://uni.example/2")
        val group = store.createGroupThread(listOf(university.id, calendar.id), "Semester")
        store.saveMessage(group.id, "user", "What is due?")
        store.saveAgentMessage(group.id, calendar.id, "assistant", "Exam Friday.")

        val vm = viewModel(store, agents)
        var openedAgent: Long? = null
        var managedGroup: Long? = null
        compose.setContent {
            StrawberryTheme {
                HomeScreen(
                    vm = vm,
                    onNewChat = {},
                    onOpenChat = {},
                    onSettings = {},
                    onOpenAgent = { openedAgent = it },
                    onManageGroup = { managedGroup = it },
                )
            }
        }

        compose.onNodeWithText("Check the uni portal daily").assertIsDisplayed()
        compose.onNodeWithText("University · Main chat").assertIsDisplayed()
        compose.onNodeWithText("Group · University, Calendar").assertIsDisplayed()
        compose.onNodeWithContentDescription("University avatar").assertIsDisplayed()
        compose.onNodeWithContentDescription("Group avatar for Semester: 🎓 🗓️").assertIsDisplayed()
        compose.onAllNodesWithText("Answered", substring = true).assertCountEquals(2)
        compose.onNodeWithText("2 sources", substring = true).assertIsDisplayed()

        compose.onNodeWithContentDescription("Open agent: University").performClick()
        compose.onNodeWithContentDescription("Manage group: Semester").performClick()

        assertEquals(university.id, openedAgent)
        assertEquals(group.id, managedGroup)
    }

    @Test
    fun `group avatar maps member emojis by id when agents share a name`() {
        val agents = AgentStore(app)
        val store = ChatStore(app)
        val university = agents.create("University", "Checks the portal.", "Check daily.", avatarEmoji = "🎓")
        val calendar = agents.create("Calendar", "Tracks events.", "Track exams.", avatarEmoji = "🗓️")
        store.writableDatabase.execSQL(
            "UPDATE agents SET name = ? WHERE id = ?",
            arrayOf<Any>("University", calendar.id),
        )
        val group = store.createGroupThread(listOf(university.id, calendar.id), "Semester")
        store.saveMessage(group.id, "user", "What is due?")
        val vm = viewModel(store, agents)
        compose.setContent {
            StrawberryTheme {
                HomeScreen(vm = vm, onNewChat = {}, onOpenChat = {}, onSettings = {})
            }
        }

        compose.onNodeWithContentDescription("Group avatar for Semester: 🎓 🗓️").assertIsDisplayed()
    }

    @Test
    fun `new group dialog shows agent avatars and creates a group`() {
        val agents = AgentStore(app)
        val store = ChatStore(app)
        val university = agents.create("University", "Checks the portal.", "Check daily.", avatarEmoji = "🎓")
        val calendar = agents.create("Calendar", "Tracks events.", "Track exams.", avatarEmoji = "🗓️")
        val vm = viewModel(store, agents)
        var opened: Long? = null
        compose.setContent {
            StrawberryTheme {
                HomeScreen(
                    vm = vm,
                    onNewChat = {},
                    onOpenChat = {},
                    onSettings = {},
                    onOpenGroup = { opened = it },
                )
            }
        }

        compose.onNodeWithContentDescription("New group").performClick()
        compose.onNode(hasText("University") and hasAnyAncestor(isDialog())).assertIsDisplayed()
        compose.onNode(hasText("University") and hasAnyAncestor(isDialog())).performClick()
        compose.onNode(hasText("Calendar") and hasAnyAncestor(isDialog())).performClick()
        compose.onNodeWithText("Create group").performClick()

        assertNotNull(opened)
        val group = store.thread(opened!!)!!
        assertEquals("University, Calendar", group.title)
        assertEquals(listOf(university.id, calendar.id), store.members(group.id))
    }
}

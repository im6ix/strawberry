package ai.strawberry.ui.agents

import ai.strawberry.store.AgentStore
import ai.strawberry.store.ChatStore
import ai.strawberry.ui.theme.StrawberryTheme
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w400dp-h830dp")
class GroupManagementScreenTest {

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
    }

    @After
    fun tearDown() {
        scope.cancel()
    }

    @Test
    fun `group management edits title adds and removes members`() {
        val calendar = agents.create("Calendar", "Events.", "Track events.", avatarEmoji = "🗓️")
        val study = agents.create("Study", "Quizzes.", "Track quizzes.", avatarEmoji = "📚")
        val university = agents.create("University", "Portal.", "Check portal.", avatarEmoji = "🎓")
        val group = store.createGroupThread(listOf(calendar.id, study.id), "Semester")
        val vm = GroupManagementViewModel(group.id, store, agents, scope)
        compose.setContent {
            StrawberryTheme {
                GroupManagementScreen(vm, onBack = {})
            }
        }

        compose.onNodeWithText("Semester").assertIsDisplayed()
        compose.onNodeWithText("Calendar").assertIsDisplayed()
        compose.onNodeWithText("Study").assertIsDisplayed()
        compose.onNodeWithText("University").assertIsDisplayed()

        compose.onNodeWithContentDescription("Group title").performTextClearance()
        compose.onNodeWithContentDescription("Group title").performTextInput("Semester 2")
        compose.onNodeWithContentDescription("Save group title").performClick()
        assertEquals("Semester 2", store.thread(group.id)!!.title)

        compose.onNodeWithContentDescription("Add University").performClick()
        assertEquals(listOf(calendar.id, study.id, university.id), store.members(group.id))

        compose.onNodeWithContentDescription("Remove Calendar").performClick()
        assertEquals(listOf(study.id, university.id), store.members(group.id))
        compose.onNodeWithContentDescription("Remove Calendar").assertDoesNotExist()
        compose.onNodeWithContentDescription("Add Calendar").assertIsDisplayed()
    }

    @Test
    fun `last remaining member cannot be removed`() {
        val calendar = agents.create("Calendar", "Events.", "Track events.")
        val group = store.createGroupThread(listOf(calendar.id), "Solo")
        val vm = GroupManagementViewModel(group.id, store, agents, scope)
        compose.setContent {
            StrawberryTheme {
                GroupManagementScreen(vm, onBack = {})
            }
        }

        compose.onNodeWithText("A group needs at least one member.").assertIsDisplayed()
        compose.onNodeWithContentDescription("Remove Calendar").assertIsNotEnabled()
        assertEquals(listOf(calendar.id), store.members(group.id))
    }
}

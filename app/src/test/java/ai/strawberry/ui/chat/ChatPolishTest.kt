package ai.strawberry.ui.chat

import ai.strawberry.assist.AssistRequest
import ai.strawberry.store.AgentStore
import ai.strawberry.store.ChatStore
import ai.strawberry.ui.theme.StrawberryTheme
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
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
class ChatPolishTest {

    @get:Rule val compose = createComposeRule()

    private val app get() = RuntimeEnvironment.getApplication()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    private lateinit var agents: AgentStore
    private lateinit var store: ChatStore

    private class NoAssist : AssistSession {
        override val pending: StateFlow<AssistRequest?> = MutableStateFlow(null)
        override suspend fun request(url: String): Boolean = false
        override fun onAssistTapped() = Unit
        override fun continueAfterHuman() = Unit
        override fun cancel() = Unit
    }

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

    private fun viewModel(): ChatViewModel = ChatViewModel(
        store = store,
        newRunner = { throw AssertionError("legacy runner must not be used") },
        assist = NoAssist(),
        scope = scope,
        defaultModel = { "model-a" },
        agents = agents,
    )

    @Test
    fun `direct chat header shows agent avatar and name and opens management`() {
        val university = agents.create(
            name = "University",
            description = "Checks the portal.",
            instructions = "Check daily.",
            avatarEmoji = "🎓",
            avatarColor = "#123456",
        )
        val main = store.mainThread(university.id)
        val vm = viewModel()
        vm.open(main.id)
        var managed = 0
        compose.setContent {
            StrawberryTheme {
                ChatScreen(
                    vm = vm,
                    onBack = {},
                    onNewChat = {},
                    onAssist = {},
                    onManage = { managed++ },
                )
            }
        }

        compose.onNodeWithText("University").assertIsDisplayed()
        compose.onNodeWithText("🎓").assertIsDisplayed()
        compose.onNodeWithText("Message University…").assertIsDisplayed()
        compose.onNodeWithContentDescription("Open agent: University").performClick()
        assertEquals(1, managed)
    }

    @Test
    fun `group chat header shows title and members and labels a single speaker`() {
        val study = agents.create(
            name = "Study",
            description = "Quizzes.",
            instructions = "Track quizzes.",
            avatarEmoji = "📚",
            avatarColor = "#D95D6E",
        )
        val calendar = agents.create(
            name = "Calendar",
            description = "Events.",
            instructions = "Track events.",
            avatarEmoji = "🗓️",
            avatarColor = "#4F8A8B",
        )
        val group = store.createGroupThread(listOf(study.id, calendar.id), "Semester")
        store.saveMessage(group.id, "user", "What is due?")
        store.saveAgentMessage(group.id, study.id, "assistant", "Quiz on Friday.")
        val vm = viewModel()
        vm.open(group.id)
        var managed = 0
        compose.setContent {
            StrawberryTheme {
                ChatScreen(
                    vm = vm,
                    onBack = {},
                    onNewChat = {},
                    onAssist = {},
                    onManage = { managed++ },
                )
            }
        }

        compose.onNodeWithText("Semester").assertIsDisplayed()
        compose.onNodeWithText("Group chat").assertIsDisplayed()
        compose.onNodeWithText("Members: Study · Calendar").assertIsDisplayed()
        compose.onNodeWithText("Study").assertIsDisplayed()
        compose.onNodeWithText("📚").assertIsDisplayed()
        compose.onNodeWithText("Message the group…").assertIsDisplayed()
        compose.onNodeWithContentDescription("Manage group: Semester").performClick()
        assertEquals(1, managed)
    }

    @Test
    fun `direct thread labels speakers when more than one agent speaks`() {
        val university = agents.create(
            name = "University",
            description = "Checks the portal.",
            instructions = "Check daily.",
            avatarEmoji = "🎓",
        )
        val calendar = agents.create(
            name = "Calendar",
            description = "Events.",
            instructions = "Track events.",
            avatarEmoji = "🗓️",
        )
        val main = store.mainThread(university.id)
        store.saveMessage(main.id, "user", "What is due?")
        store.saveAgentMessage(main.id, university.id, "assistant", "Checking the portal.")
        store.saveAgentMessage(main.id, calendar.id, "assistant", "Exam next week.")
        val vm = viewModel()
        vm.open(main.id)
        compose.setContent {
            StrawberryTheme {
                ChatScreen(vm = vm, onBack = {}, onNewChat = {}, onAssist = {})
            }
        }

        compose.onAllNodesWithText("University").assertCountEquals(2)
        compose.onNodeWithText("Calendar").assertIsDisplayed()
        compose.onNodeWithText("Exam next week.").assertIsDisplayed()
    }
}

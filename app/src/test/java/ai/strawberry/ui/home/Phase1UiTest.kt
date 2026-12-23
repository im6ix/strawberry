package ai.strawberry.ui.home

import ai.strawberry.assist.AssistRequest
import ai.strawberry.net.ModelCatalog
import ai.strawberry.net.ModelInfo
import ai.strawberry.store.AgentStore
import ai.strawberry.store.ChatStore
import ai.strawberry.ui.chat.AssistSession
import ai.strawberry.ui.chat.ChatScreen
import ai.strawberry.ui.chat.ChatViewModel
import ai.strawberry.ui.theme.StrawberryTheme
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w400dp-h830dp")
class Phase1UiTest {

    @get:Rule val compose = createComposeRule()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)

    @After
    fun tearDown() {
        scope.cancel()
        ModelCatalog.clear()
    }

    private class NoAssist : AssistSession {
        override val pending: StateFlow<AssistRequest?> = MutableStateFlow(null)
        override suspend fun request(url: String): Boolean = false
        override fun onAssistTapped() = Unit
        override fun continueAfterHuman() = Unit
        override fun cancel() = Unit
    }

    @Test
    fun `home shows new group dialog and creates group from chosen agents`() {
        val app = RuntimeEnvironment.getApplication()
        app.deleteDatabase("strawberry.db")
        val agents = AgentStore(app)
        val store = ChatStore(app)
        val second = agents.create("Calendar", "Manages events.", "Track exams.")
        val vm = ChatsViewModel(
            store,
            scope,
            app.getSharedPreferences("strawberry", 0),
            agents,
        )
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
        compose.onNodeWithText("Choose the agents who should be in this group chat.").assertIsDisplayed()
        compose.onNode(hasText("Strawberry") and hasAnyAncestor(isDialog())).performClick()
        compose.onNodeWithText("Calendar").performClick()
        compose.onNodeWithText("Create group").performClick()

        assertNotNull(opened)
        val group = store.thread(opened!!)!!
        assertEquals(listOf(agents.strawberry().id, second.id), store.members(group.id))
        assertEquals("Strawberry, Calendar", group.title)
    }

    @Test
    fun `chat header names group and speaker labels appear when more than one agent speaks`() {
        val app = RuntimeEnvironment.getApplication()
        app.deleteDatabase("strawberry.db")
        val agents = AgentStore(app)
        val store = ChatStore(app)
        val study = agents.create("Study", "Quizzes.", "Track quizzes.")
        val calendar = agents.create("Calendar", "Events.", "Track events.")
        val group = store.createGroupThread(listOf(study.id, calendar.id), "Semester")
        store.saveMessage(group.id, "user", "what is up?")
        store.saveAgentMessage(group.id, study.id, "assistant", "Quiz on Friday.")
        store.saveAgentMessage(group.id, calendar.id, "assistant", "Exam next week.")
        val vm = ChatViewModel(
            store = store,
            newRunner = { throw AssertionError("not used") },
            assist = NoAssist(),
            scope = scope,
            agents = agents,
        )
        vm.open(group.id)
        compose.setContent {
            StrawberryTheme {
                ChatScreen(vm = vm, onBack = {}, onNewChat = {}, onAssist = {})
            }
        }

        compose.onNodeWithText("Semester").assertIsDisplayed()
        compose.onNodeWithText("Group chat").assertIsDisplayed()
        compose.onNodeWithContentDescription("Model:", substring = true).assertDoesNotExist()
        compose.onNodeWithText("Study").assertIsDisplayed()
        compose.onNodeWithText("Calendar").assertIsDisplayed()
        compose.onNodeWithText("Quiz on Friday.").assertIsDisplayed()
        compose.onNodeWithText("Exam next week.").assertIsDisplayed()
    }

    @Test
    fun `chat vision warning checks the direct agent model override`() {
        ModelCatalog.update(
            listOf(
                ModelInfo("vision-model", "Vision Model", 128_000, true),
                ModelInfo("text-only", "Text Only", 128_000, false),
            ),
        )
        val app = RuntimeEnvironment.getApplication()
        app.deleteDatabase("strawberry.db")
        val agents = AgentStore(app)
        val store = ChatStore(app)
        val strawberry = agents.strawberry()
        agents.update(strawberry.copy(modelId = "text-only"))
        val main = store.mainThread(strawberry.id)
        val image = File(app.filesDir, "agent-vision-${System.nanoTime()}.jpg")
        image.writeBytes(byteArrayOf(1, 2, 3))
        store.saveMessage(main.id, "user", "earlier photo", image.absolutePath, "image/jpeg")
        val vm = ChatViewModel(
            store = store,
            newRunner = { throw AssertionError("not used") },
            assist = NoAssist(),
            scope = scope,
            defaultModel = { "vision-model" },
            agents = agents,
        )
        vm.open(main.id)
        compose.setContent {
            StrawberryTheme {
                ChatScreen(vm = vm, onBack = {}, onNewChat = {}, onAssist = {})
            }
        }

        assertEquals("text-only", vm.state.value.modelId)
        compose.onNodeWithContentDescription("Message").performTextInput("what is this?")
        compose.onNodeWithContentDescription("Send").performClick()

        compose.onNodeWithText("This model may not see images").assertIsDisplayed()
    }
}

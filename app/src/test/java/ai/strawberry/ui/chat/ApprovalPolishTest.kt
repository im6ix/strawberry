package ai.strawberry.ui.chat

import ai.strawberry.assist.AssistRequest
import ai.strawberry.store.AgentStore
import ai.strawberry.store.Approval
import ai.strawberry.store.ApprovalKind
import ai.strawberry.store.ApprovalStatus
import ai.strawberry.store.ApprovalStore
import ai.strawberry.store.ChatStore
import ai.strawberry.ui.theme.StrawberryTheme
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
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
class ApprovalPolishTest {

    @get:Rule val compose = createComposeRule()

    private val app get() = RuntimeEnvironment.getApplication()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    private lateinit var agents: AgentStore
    private lateinit var store: ChatStore
    private lateinit var approvals: ApprovalStore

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
        approvals = ApprovalStore(app)
    }

    @After
    fun tearDown() {
        scope.cancel()
    }

    private fun pending(
        threadId: Long,
        agentId: Long,
        question: String,
        now: Long = 1_000L,
    ): Approval = approvals.createPending(
        threadId = threadId,
        requestingAgentId = agentId,
        kind = ApprovalKind.ASK_USER,
        capability = null,
        toolName = "ask_user",
        toolCallId = "call_1",
        question = question,
        options = listOf("Math", "Physics"),
        expiresAt = now + 60_000L,
        now = now,
    ) { "{}" }

    private fun viewModel(): ChatViewModel = ChatViewModel(
        store = store,
        newRunner = { throw AssertionError("legacy runner must not be used") },
        assist = NoAssist(),
        scope = scope,
        defaultModel = { "model-a" },
        agents = agents,
        approvalStore = approvals,
    )

    @Test
    fun `pending approval card shows requester avatar status and options`() {
        val calendar = agents.create(
            name = "Calendar",
            description = "Events.",
            instructions = "Track events.",
            avatarEmoji = "🗓️",
            avatarColor = "#4F8A8B",
        )
        val thread = store.mainThread(calendar.id)
        pending(thread.id, calendar.id, "Which exam should I check?")
        val vm = viewModel()
        vm.open(thread.id)
        compose.setContent {
            StrawberryTheme { ChatScreen(vm = vm, onBack = {}, onNewChat = {}, onAssist = {}) }
        }

        compose.onNodeWithText("Which exam should I check?").assertIsDisplayed()
        compose.onAllNodesWithText("Calendar").assertCountEquals(2)
        compose.onAllNodesWithText("🗓️").assertCountEquals(2)
        compose.onNodeWithText("Pending").assertIsDisplayed()
        compose.onNodeWithText("Math").assertIsDisplayed()
        compose.onNodeWithText("Cancel").assertIsDisplayed()
    }

    @Test
    fun `expired and cancelled approval cards hide options with clear states`() {
        val calendar = agents.create(
            name = "Calendar",
            description = "Events.",
            instructions = "Track events.",
            avatarEmoji = "🗓️",
        )
        val thread = store.mainThread(calendar.id)
        val expired = pending(thread.id, calendar.id, "Expired question", now = 100L)
        approvals.expireOverdue(now = 200_000L)
        val cancelled = pending(thread.id, calendar.id, "Cancelled question", now = 200_000L)
        approvals.answer(cancelled.id, Approval.OPTION_CANCEL, now = 200_100L)
        assertEquals(ApprovalStatus.EXPIRED, approvals.get(expired.id)!!.status)
        assertEquals(ApprovalStatus.CANCELLED, approvals.get(cancelled.id)!!.status)
        val vm = viewModel()
        vm.open(thread.id)
        compose.setContent {
            StrawberryTheme { ChatScreen(vm = vm, onBack = {}, onNewChat = {}, onAssist = {}) }
        }

        compose.onNodeWithText("Expired question").assertIsDisplayed()
        compose.onNodeWithText("Expired").assertIsDisplayed()
        compose.onNodeWithText("Cancelled question").assertIsDisplayed()
        compose.onNodeWithText("Cancelled").assertIsDisplayed()
        compose.onNodeWithText("Math").assertDoesNotExist()
        compose.onNodeWithText("Cancel").assertDoesNotExist()
    }
}

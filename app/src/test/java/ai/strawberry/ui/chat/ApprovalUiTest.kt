package ai.strawberry.ui.chat

import ai.strawberry.agent.ScriptedModel
import ai.strawberry.agent.TurnChainRunner
import ai.strawberry.approval.ApprovalManager
import ai.strawberry.approval.ApprovalWorkScheduler
import ai.strawberry.assist.AssistRequest
import ai.strawberry.notify.AppPresence
import ai.strawberry.notify.ScheduleNotifier
import ai.strawberry.store.AgentStore
import ai.strawberry.store.ApprovalStatus
import ai.strawberry.store.ApprovalStore
import ai.strawberry.store.CheckpointStatus
import ai.strawberry.store.ChatEvents
import ai.strawberry.store.ChatStore
import ai.strawberry.ui.theme.StrawberryTheme
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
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
class ApprovalUiTest {

    @get:Rule val compose = createComposeRule()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    private val clock: Clock = Clock.fixed(Instant.parse("2026-12-23T09:30:00Z"), ZoneOffset.UTC)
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

    private class FakeScheduler : ApprovalWorkScheduler {
        override fun enqueueContinuation(approvalId: Long) = Unit
        override fun scheduleCleanup() = Unit
    }

    @Before
    fun setUp() {
        val app = RuntimeEnvironment.getApplication()
        app.deleteDatabase("strawberry.db")
        agents = AgentStore(app)
        store = ChatStore(app)
        approvals = ApprovalStore(app)
    }

    @After
    fun tearDown() {
        scope.cancel()
    }

    private fun viewModel(model: ScriptedModel): ChatViewModel {
        val app = RuntimeEnvironment.getApplication()
        val runnerFactory: () -> TurnChainRunner = {
            TurnChainRunner(
                store = store,
                agents = agents,
                client = model,
                defaultModel = { "model-a" },
                approvalStore = approvals,
                approvalTtlMillis = { 24L * 60L * 60L * 1000L },
                clock = clock,
                zone = ZoneOffset.UTC,
            )
        }
        val manager = ApprovalManager(
            approvals = approvals,
            agents = agents,
            chatStore = store,
            scheduleStore = null,
            notifier = ScheduleNotifier(app, AppPresence()),
            presence = AppPresence(),
            chatEvents = ChatEvents(),
            scheduler = FakeScheduler(),
            clock = clock,
            localResume = { id, emit -> runnerFactory().resumeApproval(id, emit) },
        )
        return ChatViewModel(
            store = store,
            newRunner = { throw AssertionError("legacy runner must not be used") },
            assist = NoAssist(),
            scope = scope,
            defaultModel = { "model-a" },
            agents = agents,
            newTurnChain = { runnerFactory() },
            approvalStore = approvals,
            approvalManager = manager,
        )
    }

    @Test
    fun `approval card renders options and answering resumes the parked task`() {
        val agent = agents.create("Calendar", "Manages events.", "Check exams.")
        val thread = store.mainThread(agent.id)
        val model = ScriptedModel(
            ScriptedModel.Step.Tool(
                "ask_user",
                JSONObject()
                    .put("question", "Which exam should I check?")
                    .put("options", JSONArray().put("Math").put("Physics")),
                id = "call_ask",
            ),
            ScriptedModel.Step.Answer("Checking Math now."),
        )
        val vm = viewModel(model)
        vm.open(thread.id)
        compose.setContent {
            StrawberryTheme { ChatScreen(vm = vm, onBack = {}, onNewChat = {}, onAssist = {}) }
        }

        vm.send("check my exams")
        runBlocking { withTimeout(5_000) { vm.state.first { !it.isRunning } } }

        compose.waitUntil(5_000) {
            vm.state.value.approvals.any { it.status == ApprovalStatus.PENDING }
        }
        compose.onNodeWithText("Which exam should I check?").assertExists()
        val approvalId = approvals.forThread(thread.id).single().id
        vm.open(thread.id, approvalId)
        assertEquals(approvalId, vm.state.value.focusedApprovalId)
        compose.onNodeWithText("Math").performClick()

        compose.waitUntil(10_000) {
            vm.state.value.transcript.lastOrNull()?.content == "Checking Math now."
        }
        val approval = approvals.get(approvalId)!!
        assertEquals(ApprovalStatus.ANSWERED, approval.status)
        assertEquals("Math", approval.answer)
        assertNull(vm.state.value.focusedApprovalId)
        assertTrue(vm.state.value.transcript.last().role == "assistant")
    }


    @Test
    fun `deleting an approval card cancels the parked approval and updates state`() {
        val agent = agents.create("Calendar", "Manages events.", "Check exams.")
        val thread = store.mainThread(agent.id)
        val model = ScriptedModel(
            ScriptedModel.Step.Tool(
                "ask_user",
                JSONObject()
                    .put("question", "Which exam?")
                    .put("options", JSONArray().put("Math")),
                id = "call_ask",
            ),
        )
        val vm = viewModel(model)
        vm.open(thread.id)
        vm.send("check my exams")
        runBlocking { withTimeout(5_000) { vm.state.first { !it.isRunning } } }
        val approval = approvals.forThread(thread.id).single()
        vm.open(thread.id, approval.id)
        assertEquals(approval.id, vm.state.value.focusedApprovalId)

        vm.deleteMessage(thread.id, 1)

        assertNull(vm.state.value.focusedApprovalId)
        assertEquals(ApprovalStatus.CANCELLED, approvals.get(approval.id)!!.status)
        assertEquals(CheckpointStatus.CANCELLED, approvals.checkpointForApproval(approval.id)!!.status)
        assertEquals(listOf("user"), store.messages(thread.id).map { it.role })
        assertEquals(ApprovalStatus.CANCELLED, vm.state.value.approvals.single().status)
    }

    @Test
    fun `editing the prompt purges a pending approval card and cancels its checkpoint`() {
        val agent = agents.create("Calendar", "Manages events.", "Check exams.")
        val thread = store.mainThread(agent.id)
        val model = ScriptedModel(
            ScriptedModel.Step.Tool(
                "ask_user",
                JSONObject()
                    .put("question", "Which exam?")
                    .put("options", JSONArray().put("Math")),
                id = "call_ask",
            ),
        )
        val vm = viewModel(model)
        vm.open(thread.id)
        vm.send("check my exams")
        runBlocking { withTimeout(5_000) { vm.state.first { !it.isRunning } } }
        val approval = approvals.forThread(thread.id).single()

        vm.editMessage(0)

        assertEquals(emptyList<ai.strawberry.store.StoredMessage>(), store.messages(thread.id))
        assertEquals(ApprovalStatus.CANCELLED, approvals.get(approval.id)!!.status)
        assertEquals(CheckpointStatus.CANCELLED, approvals.checkpointForApproval(approval.id)!!.status)
        assertEquals(ApprovalStatus.CANCELLED, vm.state.value.approvals.single().status)
    }

    @Test
    fun `cancel card action aborts the task`() {
        val agent = agents.create("Calendar", "Manages events.", "Check exams.")
        val thread = store.mainThread(agent.id)
        val model = ScriptedModel(
            ScriptedModel.Step.Tool(
                "ask_user",
                JSONObject()
                    .put("question", "Proceed?")
                    .put("options", JSONArray().put("Yes")),
                id = "call_ask",
            ),
        )
        val vm = viewModel(model)
        vm.open(thread.id)
        compose.setContent {
            StrawberryTheme { ChatScreen(vm = vm, onBack = {}, onNewChat = {}, onAssist = {}) }
        }

        vm.send("do it")
        runBlocking { withTimeout(5_000) { vm.state.first { !it.isRunning } } }
        compose.onNodeWithText("Cancel").performClick()
        compose.waitUntil(5_000) {
            vm.state.value.approvals.singleOrNull()?.status == ApprovalStatus.CANCELLED
        }
        assertTrue(store.messages(thread.id).none { it.role == "assistant" })
        compose.onNodeWithText("Cancelled").assertExists()
    }
}

package ai.strawberry.ui.chat

import ai.strawberry.agent.ScriptedModel
import ai.strawberry.agent.TurnChainRunner
import ai.strawberry.approval.ApprovalManager
import ai.strawberry.approval.ApprovalResult
import ai.strawberry.approval.ApprovalWorkScheduler
import ai.strawberry.assist.AssistRequest
import ai.strawberry.net.ChatModel
import ai.strawberry.net.ChatRequest
import ai.strawberry.net.ChatResult
import ai.strawberry.net.StreamEvent
import ai.strawberry.notify.AppPresence
import ai.strawberry.notify.ScheduleNotifier
import ai.strawberry.store.AgentStore
import ai.strawberry.store.ApprovalStatus
import ai.strawberry.store.ApprovalStore
import ai.strawberry.store.ChatEvents
import ai.strawberry.store.ChatStore
import ai.strawberry.store.CheckpointStatus
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ChatViewModelApprovalTest {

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

    private class BlockingCallModel(private val blockCall: Int) : ChatModel {
        private val scripted = ScriptedModel()
        var calls = 0
        val entered = CompletableDeferred<Unit>()
        private val release = CompletableDeferred<Unit>()

        fun enqueue(step: ScriptedModel.Step) = scripted.enqueue(step)

        override suspend fun streamChat(req: ChatRequest, onEvent: (StreamEvent) -> Unit): ChatResult {
            calls++
            if (calls == blockCall) {
                entered.complete(Unit)
                release.await()
            }
            return scripted.streamChat(req, onEvent)
        }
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

    private class TwoStageModel : ChatModel {
        private val scripted = ScriptedModel()
        var calls = 0
        val activeEntered = CompletableDeferred<Unit>()
        val activeRelease = CompletableDeferred<Unit>()
        val continuationEntered = CompletableDeferred<Unit>()
        val continuationRelease = CompletableDeferred<Unit>()

        fun enqueue(step: ScriptedModel.Step) = scripted.enqueue(step)

        override suspend fun streamChat(req: ChatRequest, onEvent: (StreamEvent) -> Unit): ChatResult {
            calls++
            if (calls == 2) {
                activeEntered.complete(Unit)
                activeRelease.await()
            } else if (calls == 3) {
                onEvent(StreamEvent.TextDelta("Checking"))
                continuationEntered.complete(Unit)
                continuationRelease.await()
            }
            return scripted.streamChat(req, onEvent)
        }
    }

    private fun approvalViewModel(model: ChatModel, threadId: Long): ChatViewModel {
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
        val vm = ChatViewModel(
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
        vm.open(threadId)
        return vm
    }

    @Test
    fun `queued continuation becomes the visible running run and rejects sends`() {
        val agent = agents.create("Calendar", "Manages events.", "Check exams.")
        val thread = store.mainThread(agent.id)
        val model = TwoStageModel()
        model.enqueue(
            ScriptedModel.Step.Tool(
                "ask_user",
                JSONObject()
                    .put("question", "Which exam?")
                    .put("options", JSONArray().put("Math")),
                id = "call_ask",
            ),
        )
        model.enqueue(ScriptedModel.Step.Answer("Second done."))
        model.enqueue(ScriptedModel.Step.Answer("Math checked."))
        val vm = approvalViewModel(model, thread.id)

        vm.send("check my exams")
        runBlocking { withTimeout(5_000) { vm.state.first { !it.isRunning } } }
        val approval = approvals.forThread(thread.id).single()

        vm.send("run something else")
        runBlocking { withTimeout(5_000) { model.activeEntered.await() } }
        vm.answerApproval(approval.id, "Math")
        model.activeRelease.complete(Unit)
        runBlocking { withTimeout(5_000) { model.continuationEntered.await() } }

        assertTrue(vm.state.value.isRunning)
        assertEquals("Checking", vm.state.value.answer)
        val count = store.messages(thread.id).size
        assertFalse(vm.send("should wait"))
        assertEquals(count, store.messages(thread.id).size)

        model.continuationRelease.complete(Unit)
        val done = runBlocking { withTimeout(5_000) { vm.state.first { !it.isRunning } } }
        assertEquals("Math checked.", done.answer)
        assertEquals("Math checked.", store.messages(thread.id).last().content)
    }

    @Test
    fun `editMessage stops a continuation queued behind an active chain`() {
        val agent = agents.create("Calendar", "Manages events.", "Check exams.")
        val thread = store.mainThread(agent.id)
        val model = TwoStageModel()
        model.enqueue(
            ScriptedModel.Step.Tool(
                "ask_user",
                JSONObject()
                    .put("question", "Which exam?")
                    .put("options", JSONArray().put("Math")),
                id = "call_ask",
            ),
        )
        model.enqueue(ScriptedModel.Step.Answer("Second done."))
        model.enqueue(ScriptedModel.Step.Answer("Math checked."))
        val vm = approvalViewModel(model, thread.id)

        vm.send("check my exams")
        runBlocking { withTimeout(5_000) { vm.state.first { !it.isRunning } } }
        val approval = approvals.forThread(thread.id).single()
        vm.send("run something else")
        runBlocking { withTimeout(5_000) { model.activeEntered.await() } }
        vm.answerApproval(approval.id, "Math")
        assertEquals(ApprovalStatus.ANSWERED, approvals.get(approval.id)!!.status)

        vm.editMessage(0)

        runBlocking {
            withTimeout(5_000) {
                while (approvals.checkpointForApproval(approval.id)!!.status != CheckpointStatus.CANCELLED) {
                    delay(10)
                }
                delay(50)
            }
        }
        assertEquals(CheckpointStatus.CANCELLED, approvals.checkpointForApproval(approval.id)!!.status)
        assertEquals(2, model.calls)
        assertTrue(store.messages(thread.id).none { it.role == "assistant" })
    }

    @Test
    fun `deleting a card while a foreground continuation waits does not resume`() {
        val app = RuntimeEnvironment.getApplication()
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
            ScriptedModel.Step.Answer("Should not run."),
        )
        val runner = TurnChainRunner(
            store = store,
            agents = agents,
            client = model,
            defaultModel = { "model-a" },
            approvalStore = approvals,
            approvalTtlMillis = { 24L * 60L * 60L * 1000L },
            clock = clock,
            zone = ZoneOffset.UTC,
        )
        val manager = ApprovalManager(
            approvals = approvals,
            agents = agents,
            chatStore = store,
            scheduleStore = null,
            notifier = ScheduleNotifier(app, AppPresence()),
            presence = AppPresence().apply { setForeground(true) },
            chatEvents = ChatEvents(),
            scheduler = FakeScheduler(),
            clock = clock,
        )
        val parked = runBlocking { runner.run(thread.id, "check my exams") }
        val approval = approvals.get(parked.approvalId!!)!!
        val started = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()

        val result = runBlocking {
            var outcome: ApprovalResult? = null
            val job = launch {
                outcome = manager.answerAndResume(
                    approvalId = approval.id,
                    option = "Math",
                    runner = runner,
                    beforeResume = {
                        started.complete(Unit)
                        gate.await()
                    },
                )
            }
            started.await()
            val removed = store.deleteMessageAt(thread.id, 1)
            manager.onApprovalCardsRemoved(removed, "message deleted")
            gate.complete(Unit)
            job.join()
            outcome
        }

        assertTrue(result is ApprovalResult.Cancelled || result is ApprovalResult.Dropped)
        assertEquals(1, model.requests.size)
        assertEquals(CheckpointStatus.CANCELLED, approvals.checkpointForApproval(approval.id)!!.status)
        assertTrue(store.messages(thread.id).none { it.role == "assistant" })
    }

    @Test
    fun `stop cancels a continuation queued behind an active chain`() {
        val app = RuntimeEnvironment.getApplication()
        val agent = agents.create("Calendar", "Manages events.", "Check exams.")
        val thread = store.mainThread(agent.id)
        val model = BlockingCallModel(blockCall = 2)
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
        val vm = ChatViewModel(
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
        vm.open(thread.id)
        model.enqueue(
            ScriptedModel.Step.Tool(
                "ask_user",
                JSONObject()
                    .put("question", "Which exam?")
                    .put("options", JSONArray().put("Math")),
                id = "call_ask",
            ),
        )
        vm.send("check my exams")
        runBlocking { withTimeout(5_000) { vm.state.first { !it.isRunning } } }
        val approval = approvals.forThread(thread.id).single()

        model.enqueue(ScriptedModel.Step.Answer("Checking Math now."))
        vm.send("run something else")
        runBlocking { withTimeout(5_000) { model.entered.await() } }

        vm.answerApproval(approval.id, "Math")
        assertEquals(ApprovalStatus.ANSWERED, approvals.get(approval.id)!!.status)
        vm.stop()

        runBlocking {
            withTimeout(5_000) {
                while (approvals.checkpointForApproval(approval.id)!!.status != CheckpointStatus.CANCELLED) {
                    delay(10)
                }
            }
        }
        assertEquals(CheckpointStatus.CANCELLED, approvals.checkpointForApproval(approval.id)!!.status)
        assertTrue(store.messages(thread.id).none { it.role == "assistant" })
        assertEquals(2, model.calls)
    }

    @Test
    fun `stop cancels every queued approval continuation`() {
        val app = RuntimeEnvironment.getApplication()
        val agent = agents.create("Calendar", "Manages events.", "Check exams.")
        val thread = store.mainThread(agent.id)
        val model = BlockingCallModel(blockCall = 3)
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
        val vm = ChatViewModel(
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
        vm.open(thread.id)
        model.enqueue(
            ScriptedModel.Step.Tool(
                "ask_user",
                JSONObject()
                    .put("question", "Which exam?")
                    .put("options", JSONArray().put("Math")),
                id = "call_ask_1",
            ),
        )
        vm.send("check my exams")
        runBlocking { withTimeout(5_000) { vm.state.first { !it.isRunning } } }
        model.enqueue(
            ScriptedModel.Step.Tool(
                "ask_user",
                JSONObject()
                    .put("question", "Which topic?")
                    .put("options", JSONArray().put("Bio")),
                id = "call_ask_2",
            ),
        )
        vm.send("check my topics")
        runBlocking { withTimeout(5_000) { vm.state.first { !it.isRunning } } }
        val pending = approvals.pendingForThread(thread.id)
        assertEquals(2, pending.size)

        vm.send("run something else")
        runBlocking { withTimeout(5_000) { model.entered.await() } }
        vm.answerApproval(pending[0].id, "Math")
        vm.answerApproval(pending[1].id, "Bio")
        vm.stop()

        runBlocking {
            withTimeout(5_000) {
                while (pending.any {
                        approvals.checkpointForApproval(it.id)!!.status != CheckpointStatus.CANCELLED
                    }
                ) {
                    delay(10)
                }
            }
            delay(50)
        }
        pending.forEach { approval ->
            assertEquals(CheckpointStatus.CANCELLED, approvals.checkpointForApproval(approval.id)!!.status)
        }
        assertEquals(3, model.calls)
        assertTrue(store.messages(thread.id).none { it.role == "assistant" })
    }
}

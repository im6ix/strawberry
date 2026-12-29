package ai.strawberry.ui.chat

import ai.strawberry.agent.ScriptedModel
import ai.strawberry.agent.TurnChainRunner
import ai.strawberry.assist.AssistRequest
import ai.strawberry.net.ChatModel
import ai.strawberry.net.ChatRequest
import ai.strawberry.net.ChatResult
import ai.strawberry.net.PendingToolCall
import ai.strawberry.net.StreamEvent
import ai.strawberry.store.AgentStore
import ai.strawberry.store.ApprovalStore
import ai.strawberry.store.ChatEvents
import ai.strawberry.store.ChatStore
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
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
class ChatViewModelSpawnedRunTest {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    private val clock: Clock = Clock.fixed(Instant.parse("2026-12-23T09:30:00Z"), ZoneOffset.UTC)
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
        val app = RuntimeEnvironment.getApplication()
        app.deleteDatabase("strawberry.db")
        agents = AgentStore(app)
        store = ChatStore(app)
    }

    @After
    fun tearDown() {
        scope.cancel()
    }

    private fun viewModel(model: ChatModel): ChatViewModel = ChatViewModel(
        store = store,
        assist = NoAssist(),
        scope = scope,
        defaultModel = { "model-a" },
        agents = agents,
        newTurnChain = {
            TurnChainRunner(
                store = store,
                agents = agents,
                client = model,
                defaultModel = { "model-a" },
                clock = clock,
                zone = ZoneOffset.UTC,
            )
        },
    )

    @Test
    fun `spawned helper first run is tracked and stoppable from its chat`() {
        val helper = agents.create("University", "Checks the portal.", "Check the portal daily.")
        val main = store.mainThread(helper.id)
        val task = "Check the university website now."
        store.saveMessage(main.id, "user", task)
        val entered = CompletableDeferred<Unit>()
        val model = object : ChatModel {
            override suspend fun streamChat(
                req: ChatRequest,
                onEvent: (StreamEvent) -> Unit,
            ): ChatResult {
                entered.complete(Unit)
                awaitCancellation()
            }
        }
        val vm = viewModel(model)

        val spawned = vm.startSpawnedRun(main.id, task)
        runBlocking { withTimeout(5_000) { entered.await() } }

        vm.open(main.id)
        assertTrue("opening the helper chat shows its first run active", vm.state.value.isRunning)
        assertFalse("a second send cannot queue behind the hidden thread lock", vm.send("follow up"))
        assertEquals(listOf("user"), store.messages(main.id).map { it.role })

        vm.stop()
        assertFalse(vm.state.value.isRunning)
        assertTrue(vm.state.value.feed.any { it is FeedItem.Aborted })
        assertTrue(spawned.isCancelled)
        runBlocking { delay(50) }
        assertEquals(listOf("user"), store.messages(main.id).map { it.role })
    }

    @Test
    fun `spawned helper first run saves its answer and clears running when done`() {
        val helper = agents.create("University", "Checks the portal.", "Check the portal daily.")
        val main = store.mainThread(helper.id)
        val task = "Check the university website now."
        store.saveMessage(main.id, "user", task)
        val release = CompletableDeferred<Unit>()
        val scripted = ScriptedModel(ScriptedModel.Step.Answer("Portal has a new notice."))
        val model = object : ChatModel {
            override suspend fun streamChat(
                req: ChatRequest,
                onEvent: (StreamEvent) -> Unit,
            ): ChatResult {
                release.await()
                return scripted.streamChat(req, onEvent)
            }
        }
        val vm = viewModel(model)

        val spawned = vm.startSpawnedRun(main.id, task)
        vm.open(main.id)
        assertTrue(vm.state.value.isRunning)

        release.complete(Unit)
        val done = runBlocking {
            withTimeout(5_000) {
                vm.state.first { !it.isRunning && it.answer == "Portal has a new notice." }
            }
        }
        assertTrue(spawned.isCompleted)
        assertEquals(listOf("user", "assistant"), done.transcript.map { it.role })
        assertEquals("Portal has a new notice.", store.messages(main.id).last().content)
    }

    @Test
    fun `opening another chat does not claim the spawned run is running there`() {
        val helper = agents.create("University", "Checks the portal.", "Check the portal daily.")
        val helperMain = store.mainThread(helper.id)
        val other = store.newChat()
        val task = "Check the university website now."
        store.saveMessage(helperMain.id, "user", task)
        val model = object : ChatModel {
            override suspend fun streamChat(
                req: ChatRequest,
                onEvent: (StreamEvent) -> Unit,
            ): ChatResult = awaitCancellation()
        }
        val vm = viewModel(model)

        vm.startSpawnedRun(helperMain.id, task)
        vm.open(other)

        assertFalse(vm.state.value.isRunning)
        vm.open(helperMain.id)
        assertTrue(vm.state.value.isRunning)
        vm.stop()
    }

    @Test
    fun `spawn approval hands the helper first run to view model tracking`() {
        val approvals = ApprovalStore(RuntimeEnvironment.getApplication())
        val helperEntered = CompletableDeferred<Unit>()
        val helperRelease = CompletableDeferred<Unit>()
        var parentSpawned = false
        var parentReplySent = false
        var helperStarted = false
        val model = object : ChatModel {
            override suspend fun streamChat(
                req: ChatRequest,
                onEvent: (StreamEvent) -> Unit,
            ): ChatResult {
                val system = req.messages.firstOrNull { it.role == "system" }?.content.orEmpty()
                if (system.startsWith("You are University")) {
                    if (!helperStarted) {
                        helperStarted = true
                        helperEntered.complete(Unit)
                        helperRelease.await()
                        return sendMessageResult("Portal has a new notice.")
                    }
                    return ChatResult("", emptyList())
                }
                if (!parentSpawned) {
                    parentSpawned = true
                    val args = JSONObject()
                        .put("name", "University")
                        .put("avatar", "🎓")
                        .put("description", "Checks the portal.")
                        .put("instructions", "Check the portal daily.")
                        .put("task", "Check the university website now.")
                    return ChatResult(
                        "",
                        listOf(
                            PendingToolCall(
                                index = 0,
                                id = "call_spawn",
                                name = "spawn_agent",
                                args = args.toString(),
                            ),
                        ),
                    )
                }
                if (!parentReplySent) {
                    parentReplySent = true
                    return sendMessageResult("Created University.")
                }
                return ChatResult("", emptyList())
            }
        }
        val events = ChatEvents()
        val refreshed = mutableListOf<Long>()
        scope.launch { events.changed.collect { refreshed += it } }
        lateinit var vm: ChatViewModel
        val runnerFactory: () -> TurnChainRunner = {
            TurnChainRunner(
                store = store,
                agents = agents,
                client = model,
                defaultModel = { "model-a" },
                approvalStore = approvals,
                approvalTtlMillis = { 60_000L },
                clock = clock,
                zone = ZoneOffset.UTC,
                spawnStarter = spawnStarterFor(events) { threadId, task ->
                    vm.startSpawnedRun(threadId, task)
                },
            )
        }
        vm = ChatViewModel(
            store = store,
            assist = NoAssist(),
            scope = scope,
            defaultModel = { "model-a" },
            agents = agents,
            newTurnChain = { runnerFactory() },
            approvalStore = approvals,
        )
        val runner = runnerFactory()
        val strawberry = agents.strawberry()
        val parent = store.mainThread(strawberry.id)

        val parked = runBlocking { runner.run(parent.id, "check my uni site daily") }
        val approval = approvals.get(parked.approvalId!!)!!
        approvals.answer(approval.id, "Create", clock.millis())
        runBlocking { runner.resumeApproval(approval.id) }
        runBlocking { withTimeout(5_000) { helperEntered.await() } }

        val helper = agents.findByName("University")!!
        val helperMain = store.mainThread(helper.id)
        runBlocking {
            withTimeout(5_000) {
                while (refreshed.none { it == helperMain.id }) delay(10)
            }
        }
        assertEquals(1, refreshed.count { it == helperMain.id })
        assertEquals("Check the university website now.", store.messages(helperMain.id).single().content)
        assertEquals("Created University.", store.messages(parent.id).last().content)

        vm.open(helperMain.id)
        assertTrue("the helper first run is visible from its chat", vm.state.value.isRunning)
        assertFalse("a send cannot queue behind the hidden thread lock", vm.send("follow up"))

        helperRelease.complete(Unit)
        val done = runBlocking {
            withTimeout(5_000) {
                vm.state.first { !it.isRunning && it.answer == "Portal has a new notice." }
            }
        }
        runBlocking {
            withTimeout(5_000) {
                while (refreshed.count { it == helperMain.id } < 2) delay(10)
            }
        }
        assertEquals(2, refreshed.count { it == helperMain.id })
        assertEquals(listOf("user", "assistant"), done.transcript.map { it.role })
        assertEquals("Portal has a new notice.", store.messages(helperMain.id).last().content)
    }

    @Test
    fun `production spawn starter refreshes when stop cancels the spawned run`() {
        val events = ChatEvents()
        val helper = agents.create("University", "Checks the portal.", "Check the portal daily.")
        val main = store.mainThread(helper.id)
        val task = "Check the university website now."
        store.saveMessage(main.id, "user", task)
        val entered = CompletableDeferred<Unit>()
        val model = object : ChatModel {
            override suspend fun streamChat(
                req: ChatRequest,
                onEvent: (StreamEvent) -> Unit,
            ): ChatResult {
                entered.complete(Unit)
                awaitCancellation()
            }
        }
        val refreshed = mutableListOf<Long>()
        scope.launch { events.changed.collect { refreshed += it } }
        val vm = viewModel(model)
        val starter = spawnStarterFor(events, vm::startSpawnedRun)

        runBlocking { starter(helper, main, task) }
        runBlocking { withTimeout(5_000) { entered.await() } }
        vm.open(main.id)
        assertTrue(vm.state.value.isRunning)
        assertEquals(1, refreshed.count { it == main.id })

        vm.stop()
        runBlocking {
            withTimeout(5_000) {
                while (refreshed.count { it == main.id } < 2) delay(10)
            }
        }

        assertEquals(2, refreshed.count { it == main.id })
        assertFalse(vm.state.value.isRunning)
        assertEquals(listOf("user"), store.messages(main.id).map { it.role })
    }
}

package ai.strawberry.ui.chat

import ai.strawberry.agent.ScriptedModel
import ai.strawberry.agent.TurnChainRunner
import ai.strawberry.approval.ApprovalManager
import ai.strawberry.approval.ApprovalWorkScheduler
import ai.strawberry.assist.AssistRequest
import ai.strawberry.net.ChatModel
import ai.strawberry.net.ChatRequest
import ai.strawberry.net.ChatResult
import ai.strawberry.net.PendingToolCall
import ai.strawberry.net.StreamEvent
import ai.strawberry.notify.AppPresence
import ai.strawberry.notify.ScheduleNotifier
import ai.strawberry.store.AgentStore
import ai.strawberry.store.ApprovalStatus
import ai.strawberry.store.ApprovalStore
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
import org.json.JSONObject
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
class SpawnApprovalUiTest {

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

    private fun viewModel(model: ChatModel): ChatViewModel {
        val app = RuntimeEnvironment.getApplication()
        val events = ChatEvents()
        lateinit var vm: ChatViewModel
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
                spawnStarter = spawnStarterFor(events) { threadId, task ->
                    vm.startSpawnedRun(threadId, task)
                },
            )
        }
        val manager = ApprovalManager(
            approvals = approvals,
            agents = agents,
            chatStore = store,
            scheduleStore = null,
            notifier = ScheduleNotifier(app, AppPresence(), agents),
            presence = AppPresence(),
            chatEvents = events,
            scheduler = FakeScheduler(),
            clock = clock,
            localResume = { id, emit -> runnerFactory().resumeApproval(id, emit) },
        )
        vm = ChatViewModel(
            store = store,
            assist = NoAssist(),
            scope = scope,
            defaultModel = { "model-a" },
            agents = agents,
            newTurnChain = { runnerFactory() },
            approvalStore = approvals,
            approvalManager = manager,
        )
        return vm
    }

    private fun spawnStep() = ScriptedModel.Step.Tool(
        "spawn_agent",
        JSONObject()
            .put("name", "University")
            .put("avatar", "🎓")
            .put("description", "Checks the university portal for important updates.")
            .put("instructions", "Check the uni site daily and report important changes.")
            .put("task", "Check the university website now for anything important."),
        id = "call_spawn",
    )

    @Test
    fun `spawn card shows proposed helper and Create creates it`() {
        val strawberry = agents.strawberry()
        val thread = store.mainThread(strawberry.id)
        val spawn = spawnStep()
        val helperTask = "Check the university website now for anything important."
        var parentSpawned = false
        var parentReplied = false
        var helperReplied = false
        val model = object : ChatModel {
            override suspend fun streamChat(
                req: ChatRequest,
                onEvent: (StreamEvent) -> Unit,
            ): ChatResult {
                val system = req.messages.firstOrNull { it.role == "system" }?.content.orEmpty()
                if (system.startsWith("You are University")) {
                    if (!helperReplied) {
                        helperReplied = true
                        return sendMessageResult("University checked the portal.")
                    }
                    return ChatResult("", emptyList())
                }
                if (!parentSpawned) {
                    parentSpawned = true
                    return ChatResult(
                        "",
                        listOf(PendingToolCall(0, spawn.id, spawn.name, spawn.args.toString())),
                    )
                }
                if (!parentReplied) {
                    parentReplied = true
                    return sendMessageResult("Created University in its own chat.")
                }
                return ChatResult("", emptyList())
            }
        }
        val vm = viewModel(model)
        vm.open(thread.id)
        compose.setContent {
            StrawberryTheme { ChatScreen(vm = vm, onBack = {}, onNewChat = {}, onAssist = {}) }
        }

        vm.send("this is my uni website, check it daily")
        runBlocking { withTimeout(5_000) { vm.state.first { !it.isRunning } } }
        compose.waitUntil(5_000) {
            vm.state.value.approvals.any { it.status == ApprovalStatus.PENDING }
        }

        compose.onNodeWithText("Create a new agent \"University\"?").assertExists()
        compose.onNodeWithText("University").assertExists()
        compose.onNodeWithText("🎓").assertExists()
        compose.onNodeWithText("Checks the university portal for important updates.").assertExists()
        compose.onNodeWithText("Check the uni site daily and report important changes.").assertExists()
        compose.onNodeWithText("Check the university website now for anything important.").assertExists()
        compose.onNodeWithText("Create").assertExists()
        compose.onNodeWithText("Cancel").assertExists()

        compose.onNodeWithText("Create").performClick()
        compose.waitUntil(10_000) {
            val helper = agents.findByName("University")
            helper != null && !vm.state.value.isRunning &&
                store.messages(store.mainThread(helper.id).id).any { it.role == "assistant" } &&
                store.messages(thread.id).lastOrNull()?.content == "Created University in its own chat."
        }

        val helper = agents.findByName("University")
        assertNotNull(helper)
        helper!!
        assertEquals(strawberry.id, helper.createdByAgentId)
        val main = store.mainThread(helper.id)
        assertEquals(
            listOf(
                "Check the university website now for anything important.",
                "University checked the portal.",
            ),
            store.messages(main.id).map { it.content },
        )
        assertEquals("Created University in its own chat.", store.messages(thread.id).last().content)
    }

    @Test
    fun `spawn card Cancel creates nothing`() {
        val strawberry = agents.strawberry()
        val thread = store.mainThread(strawberry.id)
        val model = ScriptedModel(spawnStep())
        val vm = viewModel(model)
        vm.open(thread.id)
        compose.setContent {
            StrawberryTheme { ChatScreen(vm = vm, onBack = {}, onNewChat = {}, onAssist = {}) }
        }

        vm.send("this is my uni website, check it daily")
        runBlocking { withTimeout(5_000) { vm.state.first { !it.isRunning } } }
        compose.waitUntil(5_000) {
            vm.state.value.approvals.any { it.status == ApprovalStatus.PENDING }
        }
        compose.onNodeWithText("Cancel").performClick()
        compose.waitUntil(5_000) {
            vm.state.value.approvals.singleOrNull()?.status == ApprovalStatus.CANCELLED
        }

        assertNull(agents.findByName("University"))
        assertEquals(1, agents.list().size)
        assertEquals(1, store.threads().size)
        assertTrue(store.messages(thread.id).none { it.role == "assistant" })
    }
}

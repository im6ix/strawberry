package ai.strawberry.ui.chat

import ai.strawberry.agent.AgentDeriver
import ai.strawberry.agent.DerivedAgent
import ai.strawberry.agent.ScriptedModel
import ai.strawberry.agent.TurnChainRunner
import ai.strawberry.assist.AssistRequest
import ai.strawberry.net.ChatModel
import ai.strawberry.net.ChatRequest
import ai.strawberry.net.ChatResult
import ai.strawberry.net.StreamEvent
import ai.strawberry.store.AgentStore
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
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ChatViewModelPhase1Test {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    private lateinit var agents: AgentStore
    private lateinit var store: ChatStore
    private val clock: Clock = Clock.fixed(Instant.parse("2026-12-23T09:30:00Z"), ZoneOffset.UTC)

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

    private class NoAssist : AssistSession {
        override val pending: StateFlow<AssistRequest?> = MutableStateFlow(null)
        override suspend fun request(url: String): Boolean = false
        override fun onAssistTapped() = Unit
        override fun continueAfterHuman() = Unit
        override fun cancel() = Unit
    }

    private fun viewModel(
        model: ChatModel,
        derive: (suspend (String) -> DerivedAgent)? = null,
    ): ChatViewModel = ChatViewModel(
        store = store,
        newRunner = { throw AssertionError("legacy runner must not be used") },
        assist = NoAssist(),
        scope = scope,
        defaultModel = { "model-a" },
        agents = agents,
        newTurnChain = { _ ->
            TurnChainRunner(
                store = store,
                agents = agents,
                client = model,
                defaultModel = { "model-a" },
                clock = clock,
                zone = ZoneOffset.UTC,
            )
        },
        deriveAgent = derive ?: { request ->
            AgentDeriver(model, { "model-a" }).derive(request)
        },
    )

    @Test
    fun `fresh Strawberry default chat runs Strawberry directly and attributes its reply`() {
        val model = ScriptedModel(ScriptedModel.Step.Answer("Hello from Strawberry."))
        val vm = viewModel(model)
        val strawberry = agents.strawberry()
        val main = store.mainThread(strawberry.id)

        vm.open(main.id)
        assertEquals(main.id, vm.state.value.chatId)
        assertEquals("Strawberry", vm.state.value.agentName)
        assertTrue(!vm.state.value.pendingNewAgent)

        vm.send("hi")
        val state = runBlocking { withTimeout(5_000) { vm.state.first { !it.isRunning } } }

        assertEquals("Hello from Strawberry.", state.answer)
        assertEquals(1, agents.list().count { it.isSupervisor })
        assertEquals(listOf("user", "assistant"), store.messages(main.id).map { it.role })
        assertEquals(strawberry.id, store.messages(main.id).last().senderAgentId)
        assertEquals("Strawberry", store.summaries().single { it.id == main.id }.title)
    }

    @Test
    fun `plus starts new agent from first message derives identity creates main thread and runs`() {
        val model = ScriptedModel(
            ScriptedModel.Step.Answer(
                """{"name":"University","description":"Checks the uni portal.","instructions":"Check quizzes daily and report changes.","avatarEmoji":"🎓","avatarColor":"#123456"}""",
            ),
            ScriptedModel.Step.Answer("Checking now."),
        )
        val vm = viewModel(model)

        assertNull(agents.findByName("University"))
        vm.startNewAgent()
        assertTrue(vm.state.value.pendingNewAgent)
        assertNull(vm.state.value.agentId)
        assertEquals("Strawberry", agents.strawberry().name)

        vm.send("check my uni portal daily")
        val state = runBlocking { withTimeout(5_000) { vm.state.first { !it.isRunning } } }

        val created = agents.findByName("University")
        assertNotNull(created)
        created!!
        assertEquals("Checks the uni portal.", created.description)
        assertEquals("Check quizzes daily and report changes.", created.instructions)
        assertEquals("🎓", created.avatarEmoji)
        assertEquals("#123456", created.avatarColor)
        assertNull(created.createdByAgentId)

        val main = store.mainThread(created.id)
        assertTrue(main.isMain)
        assertEquals(created.id, state.agentId)
        assertEquals("University", state.agentName)
        assertEquals("🎓", state.agentEmoji)
        assertEquals(main.id, state.chatId)
        assertEquals("Checking now.", state.answer)
        assertTrue(!state.pendingNewAgent)
        assertTrue(!state.isGroup)

        val messages = store.messages(main.id)
        assertEquals(listOf("user", "assistant"), messages.map { it.role })
        assertEquals("check my uni portal daily", messages[0].content)
        assertNull(messages[0].senderAgentId)
        assertEquals("Checking now.", messages[1].content)
        assertEquals(created.id, messages[1].senderAgentId)

        assertEquals(2, model.requests.size)
        val agentPrompt = model.requests[1].messages.first().content
        assertTrue(agentPrompt.contains("You are University"))
        assertTrue(agentPrompt.contains("Check quizzes daily and report changes."))
        assertTrue(agentPrompt.contains("Strawberry"))
        assertTrue(agentPrompt.contains("Checks the uni portal."))
    }

    @Test
    fun `derivation failure still creates deterministic agent and runs request`() {
        val model = ScriptedModel(ScriptedModel.Step.Answer("Working on it."))
        val vm = viewModel(model, derive = { AgentDeriver(null, { "model-a" }).derive(it) })

        vm.startNewAgent()
        vm.send("Watch my calendar for exams")
        val state = runBlocking { withTimeout(5_000) { vm.state.first { !it.isRunning } } }

        val created = agents.list().single { !it.isSupervisor }
        assertTrue(created.name.isNotBlank())
        assertTrue(created.description.contains("calendar", ignoreCase = true))
        assertTrue(created.instructions.contains("calendar", ignoreCase = true))
        assertTrue(created.avatarEmoji.isNotBlank())
        assertEquals(created.id, state.agentId)
        assertEquals("Working on it.", state.answer)
        val main = store.mainThread(created.id)
        assertEquals(created.id, store.messages(main.id).last().senderAgentId)
    }

    @Test
    fun `new chat inside a direct agent chat creates another thread for the same agent`() {
        val model = ScriptedModel(
            ScriptedModel.Step.Answer(
                """{"name":"Calendar","description":"Manages events.","instructions":"Track exams.","avatarEmoji":"🗓️","avatarColor":"#4F8A8B"}""",
            ),
            ScriptedModel.Step.Answer("First answer."),
            ScriptedModel.Step.Answer("Second answer."),
        )
        val vm = viewModel(model)
        vm.startNewAgent()
        vm.send("track my exams")
        runBlocking { withTimeout(5_000) { vm.state.first { !it.isRunning } } }
        val created = agents.findByName("Calendar")!!
        val main = store.mainThread(created.id)

        vm.newDirectThreadForCurrentAgent()
        val extraState = vm.state.value
        val extraId = extraState.chatId!!
        assertTrue(extraId != main.id)
        assertEquals(created.id, extraState.agentId)
        assertEquals("Calendar", extraState.agentName)
        assertTrue(extraState.transcript.isEmpty())
        assertTrue(!store.thread(extraId)!!.isMain)
        assertEquals(created.id, store.thread(extraId)!!.ownerAgentId)
        assertEquals(main.id, store.mainThread(created.id).id)

        vm.send("and my quizzes")
        val afterSecond = runBlocking { withTimeout(5_000) { vm.state.first { !it.isRunning && it.answer.isNotEmpty() } } }
        assertEquals("Second answer.", afterSecond.answer)
        assertEquals(extraId, afterSecond.chatId)
        assertEquals(listOf("user", "assistant"), store.messages(extraId).map { it.role })
        assertEquals(created.id, store.messages(extraId).last().senderAgentId)
        // The main thread kept its own separate transcript.
        assertEquals(listOf("user", "assistant"), store.messages(main.id).map { it.role })
        assertEquals("track my exams", store.messages(main.id).first().content)
        assertEquals(2, store.threadsForAgent(created.id).count { it.kind == ai.strawberry.store.ThreadKind.DIRECT })
    }

    @Test
    fun `new chat action from a group opens Strawberry main instead of creating an extra thread`() {
        val model = ScriptedModel()
        val vm = viewModel(model)
        val a = agents.create("Alpha", "First.", "First job.")
        val b = agents.create("Beta", "Second.", "Second job.")
        val group = store.createGroupThread(listOf(a.id, b.id), "Team")
        val strawberry = agents.strawberry()
        val main = store.mainThread(strawberry.id)
        val before = store.threads().count { it.ownerAgentId == strawberry.id && it.kind == ai.strawberry.store.ThreadKind.DIRECT }

        vm.open(group.id)
        vm.newDirectThreadForCurrentAgent()

        assertEquals(main.id, vm.state.value.chatId)
        assertEquals(
            before,
            store.threads().count { it.ownerAgentId == strawberry.id && it.kind == ai.strawberry.store.ThreadKind.DIRECT },
        )
    }

    @Test
    fun `composer model selection persists to direct agent and is used by turn chain`() {
        val model = ScriptedModel(ScriptedModel.Step.Answer("Hello at the new model."))
        val vm = viewModel(model)
        val strawberry = agents.strawberry()
        val main = store.mainThread(strawberry.id)

        vm.open(main.id)
        assertEquals("model-a", vm.state.value.modelId)
        vm.setModel("model-b")

        assertEquals("model-b", vm.state.value.modelId)
        assertEquals("model-b", agents.strawberry().modelId)

        vm.send("hi")
        runBlocking { withTimeout(5_000) { vm.state.first { !it.isRunning } } }
        assertEquals("model-b", model.requests.single().model)

        vm.newDirectThreadForCurrentAgent()
        assertEquals("model-b", vm.state.value.modelId)
    }

    @Test
    fun `stored agent model override drives state and the request model`() {
        val calendar = agents.create("Calendar", "Events.", "Track events.", modelId = "model-b")
        val main = store.mainThread(calendar.id)
        val model = ScriptedModel(ScriptedModel.Step.Answer("Done."))
        val vm = viewModel(model)

        vm.open(main.id)
        assertEquals("model-b", vm.state.value.modelId)

        vm.send("check my calendar")
        runBlocking { withTimeout(5_000) { vm.state.first { !it.isRunning } } }
        assertEquals("model-b", model.requests.single().model)
    }

    @Test
    fun `new agent creation honors the model selected before the first message`() {
        val model = ScriptedModel(
            ScriptedModel.Step.Answer(
                """{"name":"University","description":"Checks the portal.","instructions":"Check daily.","avatarEmoji":"🎓","avatarColor":"#123456"}""",
            ),
            ScriptedModel.Step.Answer("Checking now."),
        )
        val vm = viewModel(model)

        vm.startNewAgent()
        vm.setModel("model-b")
        vm.send("check my uni portal daily")
        val state = runBlocking { withTimeout(5_000) { vm.state.first { !it.isRunning } } }

        val created = agents.findByName("University")!!
        assertEquals("model-b", created.modelId)
        assertEquals("model-b", state.modelId)
        assertEquals("model-b", model.requests[1].model)
    }

    @Test
    fun `group chat exposes member models and ignores a single model selection`() {
        val a = agents.create("Alpha", "First.", "First job.", modelId = "model-a")
        val b = agents.create("Beta", "Second.", "Second job.", modelId = "model-b")
        val group = store.createGroupThread(listOf(a.id, b.id), "Team")
        val vm = viewModel(ScriptedModel())

        vm.open(group.id)
        assertEquals(listOf("model-a", "model-b"), vm.state.value.memberModelIds)

        vm.setModel("model-c")
        assertEquals("model-a", agents.get(a.id)!!.modelId)
        assertEquals("model-b", agents.get(b.id)!!.modelId)
    }

    @Test
    fun `stop cancels the active turn chain and saves no assistant answer`() {
        val started = CompletableDeferred<Unit>()
        val blocking = object : ChatModel {
            override suspend fun streamChat(req: ChatRequest, onEvent: (StreamEvent) -> Unit): ChatResult {
                started.complete(Unit)
                awaitCancellation()
            }
        }
        val vm = viewModel(blocking, derive = {
            DerivedAgent("Watcher", "Watches things.", "Watch the calendar.", "🎯", "#4F8A8B")
        })

        vm.startNewAgent()
        vm.send("watch my calendar")
        runBlocking { withTimeout(5_000) { started.await() } }
        assertTrue(vm.state.value.isRunning)
        val chatId = vm.state.value.chatId!!

        vm.stop()
        val state = vm.state.value
        assertFalse(state.isRunning)
        assertTrue(state.feed.any { it is FeedItem.Aborted })
        assertTrue(store.messages(chatId).none { it.role == "assistant" })
    }
}

package ai.strawberry.ui

import ai.strawberry.agent.ActivityEvent
import ai.strawberry.agent.AgentLoop
import ai.strawberry.agent.LoopEvent
import ai.strawberry.agent.RunContext
import ai.strawberry.agent.Tool
import ai.strawberry.agent.ToolRegistry
import ai.strawberry.agent.ToolResult
import ai.strawberry.assist.AssistRequest
import ai.strawberry.browse.AssistGateway
import ai.strawberry.net.ChatRequest
import ai.strawberry.net.ChatResult
import ai.strawberry.net.GoApiClient
import ai.strawberry.net.PendingToolCall
import ai.strawberry.net.StreamEvent
import ai.strawberry.store.ChatStore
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
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ChatViewModelTest {

    private val url = "https://example.com/cf"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)

    @After
    fun tearDown() {
        scope.cancel()
    }

    private fun viewModel(
        assist: AssistSession = FakeAssist(),
        runner: (AssistGateway) -> AgentRunner,
    ): ChatViewModel = ChatViewModel(
        store = ChatStore(RuntimeEnvironment.getApplication()),
        newRunner = runner,
        assist = assist,
        scope = scope,
    )

    @Test
    fun `loop events map to feed items in order`() {
        val assist = FakeAssist()
        val args = JSONObject().put("url", "https://a.example")
        val vm = viewModel(assist) { _ ->
            AgentRunner { _, _, _, emit ->
                emit(LoopEvent.AnswerDelta("Rust "))
                emit(ActivityEvent.Searching("rust headless"))
                emit(LoopEvent.AnswerDelta("browsers"))
                emit(ActivityEvent.Visiting("https://a.example"))
                emit(ActivityEvent.Stuck("https://a.example"))
                emit(ActivityEvent.Resumed("https://a.example"))
                emit(ActivityEvent.VisitFailed("https://b.example", "HTTP 403"))
                emit(LoopEvent.ToolStarted("visit", args))
                emit(LoopEvent.ToolFinished(ToolResult(false, JSONObject().put("error", "visit failed"))))
                emit(LoopEvent.WrapUpNotice)
                emit(LoopEvent.Done(2))
                "Rust headless browsers"
            }
        }

        vm.send("find rust headless browsers")

        val state = vm.state.value
        assertEquals(
            listOf(
                FeedItem.Searching("rust headless"),
                FeedItem.Visiting("https://a.example"),
                FeedItem.Stuck("https://a.example"),
                FeedItem.Resumed("https://a.example"),
                FeedItem.VisitFailed("https://b.example", "HTTP 403"),
                FeedItem.ToolStarted("visit", args),
                FeedItem.ToolFinished("visit", false),
                FeedItem.WrapUpNotice,
                FeedItem.Done(2),
            ),
            state.feed,
        )
        assertEquals("Rust headless browsers", state.answer)
        assertFalse(state.isRunning)
        assertNull(state.assistRequest)
    }

    @Test
    fun `stop aborts and feed shows aborted`() {
        val assist = FakeAssist()
        val vm = viewModel(assist) { gateway ->
            AgentRunner { _, _, _, emit ->
                emit(ActivityEvent.Searching("rust browsers"))
                gateway.request(url)
                awaitCancellation()
            }
        }

        vm.send("find rust browsers")
        assertEquals(AssistRequest(url), vm.state.value.assistRequest)
        assertTrue(vm.state.value.isRunning)

        vm.stop()

        val state = vm.await { it.feed.lastOrNull() == FeedItem.Aborted }
        assertEquals(listOf(FeedItem.Searching("rust browsers"), FeedItem.Aborted), state.feed)
        assertFalse(state.isRunning)
        assertNull(state.assistRequest)
        assertNull(assist.pending.value)
    }

    @Test
    fun `assist request suspends and tap resumes`() {
        val assist = FakeAssist()
        val vm = viewModel(assist) { gateway ->
            AgentRunner { _, _, _, emit ->
                if (gateway.request(url)) emit(ActivityEvent.Resumed(url))
                "cleared the wall"
            }
        }

        vm.send("open the stuck page")
        assertEquals(AssistRequest(url), vm.state.value.assistRequest)
        assertTrue(vm.state.value.isRunning)

        vm.onAssistTapped()

        val state = vm.await { it.answer == "cleared the wall" }
        assertNull(state.assistRequest)
        assertFalse(state.isRunning)
        assertTrue(state.feed.contains(FeedItem.Resumed(url)))
        assertEquals(1, assist.requests)
    }

    @Test
    fun `step cap forces done`() {
        val client = AlwaysToolClient()
        val vm = viewModel { _ ->
            AgentRunner { _, turn, history, emit ->
                AgentLoop(client, ToolRegistry(listOf(EchoTool()))).run("test-model", turn, history, emit)
            }
        }

        vm.send("keep visiting")

        val state = vm.state.value
        assertEquals(20, state.feed.count { it is FeedItem.ToolFinished })
        assertTrue(state.feed.any { it is FeedItem.WrapUpNotice })
        assertTrue(state.feed.last() is FeedItem.Done)
        assertFalse(state.isRunning)
        assertTrue(state.answer.isNotBlank())
    }

    @Test
    fun `each send builds a fresh runner`() {
        var built = 0
        val vm = viewModel { _ ->
            built++
            AgentRunner { _, _, _, _ -> "ok" }
        }

        vm.send("one")
        vm.send("two")

        assertEquals(2, built)
    }

    private fun ChatViewModel.await(predicate: (ChatUiState) -> Boolean): ChatUiState =
        runBlocking { withTimeout(5_000) { state.first(predicate) } }

    private class FakeAssist : AssistSession {
        private val _pending = MutableStateFlow<AssistRequest?>(null)
        override val pending: StateFlow<AssistRequest?> = _pending
        private var waiter: CompletableDeferred<Boolean>? = null
        var requests = 0

        override suspend fun request(url: String): Boolean {
            requests++
            val deferred = CompletableDeferred<Boolean>()
            waiter = deferred
            _pending.value = AssistRequest(url)
            return try {
                deferred.await()
            } finally {
                _pending.value = null
                waiter = null
            }
        }

        override fun onAssistTapped() {
            waiter?.complete(true)
        }

        override fun cancel() {
            waiter?.complete(false)
        }
    }

    private class AlwaysToolClient : GoApiClient("https://fake.invalid/v1/chat/completions", "test-key") {
        private var calls = 0

        override suspend fun streamChat(req: ChatRequest, onEvent: (StreamEvent) -> Unit): ChatResult {
            calls++
            return ChatResult("", listOf(PendingToolCall(0, "call_$calls", "visit", "{}")))
        }
    }

    private class EchoTool : Tool {
        override val name = "visit"

        override fun schema(): JSONObject = JSONObject()
            .put("type", "function")
            .put("function", JSONObject().put("name", name))

        override suspend fun execute(args: JSONObject, ctx: RunContext): ToolResult =
            ToolResult(true, JSONObject())
    }
}

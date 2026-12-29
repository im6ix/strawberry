package ai.strawberry.ui.chat

import ai.strawberry.agent.ActivityEvent
import ai.strawberry.agent.LoopEvent
import ai.strawberry.agent.ScriptedModel
import ai.strawberry.agent.ToolResult
import ai.strawberry.assist.AssistRequest
import ai.strawberry.browse.ExtractedPage
import ai.strawberry.net.ChatMessage
import ai.strawberry.net.ChatRequest
import ai.strawberry.net.ChatResult
import ai.strawberry.net.GoApiClient
import ai.strawberry.net.PendingToolCall
import ai.strawberry.net.StreamEvent
import ai.strawberry.store.ChatStore
import ai.strawberry.store.StoredMessage
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ChatViewModelTest : ChatViewModelTestBase() {

    @Test
    fun `loop events map to feed items in order`() {
        val pages = listOf(
            ExtractedPage("", "https://a.example", "A", "A text", emptyList()),
            ExtractedPage("", "https://b.example", "B", "B text", emptyList()),
        )
        val model = ScriptedModel(
            ScriptedModel.Step.Tool("browse_probe", JSONObject(), id = "call_1"),
            ScriptedModel.Step.Answer("Rust headless browsers"),
        )
        val tool = TestTool("browse_probe") { _, ctx ->
            ctx.emit(ActivityEvent.Searching("rust headless"))
            ctx.emit(ActivityEvent.Visiting("https://a.example"))
            ctx.emit(ActivityEvent.Stuck("https://a.example"))
            ctx.emit(ActivityEvent.Resumed("https://a.example"))
            ctx.emit(ActivityEvent.VisitFailed("https://b.example", "HTTP 403"))
            pages.forEach(ctx.cache::put)
            ToolResult(true, JSONObject())
        }
        val vm = viewModel(model = model, toolFactory = { _, _ -> listOf(tool) })

        vm.send("find rust headless browsers")

        val state = vm.state.value
        assertTrue(state.feed[0] is FeedItem.ToolStarted)
        assertEquals("browse_probe", (state.feed[0] as FeedItem.ToolStarted).name)
        assertEquals(
            listOf(
                FeedItem.Searching("rust headless"),
                FeedItem.Visiting("https://a.example"),
                FeedItem.Stuck("https://a.example"),
                FeedItem.Resumed("https://a.example"),
                FeedItem.VisitFailed("https://b.example", "HTTP 403"),
                FeedItem.ToolFinished("browse_probe", true),
                FeedItem.Done(2),
            ),
            state.feed.drop(1),
        )
        assertEquals("Rust headless browsers", state.answer)
        assertFalse(state.isRunning)
        assertNull(state.assistRequest)
    }

    @Test
    fun `wrap up notice maps to feed item`() {
        assertEquals(
            listOf(FeedItem.WrapUpNotice),
            ChatUiState().withEvent(LoopEvent.WrapUpNotice, "tool").feed,
        )
    }

    @Test
    fun `tool call preamble is cleared before the final answer streams`() {
        val gate = CompletableDeferred<Unit>()
        var calls = 0
        val model = LambdaChatModel { _, onEvent ->
            when (calls++) {
                0 -> {
                    onEvent(StreamEvent.TextDelta("Let me look that up."))
                    ChatResult(
                        "Let me look that up.",
                        listOf(PendingToolCall(0, "call_1", "browse_probe", "{}")),
                    )
                }
                1 -> {
                    gate.await()
                    sendMessageResult("Final answer.")
                }
                else -> ChatResult("", emptyList())
            }
        }
        val tool = TestTool("browse_probe") { _, _ -> ToolResult(true, JSONObject()) }
        val vm = viewModel(model = model, toolFactory = { _, _ -> listOf(tool) })

        vm.send("find it")
        assertEquals("preamble must not linger as the answer", "", vm.state.value.answer)

        gate.complete(Unit)
        val state = vm.await { it.answer == "Final answer." && !it.isRunning }
        assertEquals("Final answer.", state.answer)
        assertEquals(
            listOf(
                StoredMessage("user", "find it"),
                StoredMessage("assistant", "Final answer.", senderAgentId = strawberryId()),
            ),
            state.transcript,
        )
    }

    @Test
    fun `send_message bubbles appear live without tool feed rows`() {
        val gate = CompletableDeferred<Unit>()
        val model = ScriptedModel(
            ScriptedModel.Step.Tool(
                "send_message",
                JSONObject().put("text", "on it."),
                id = "msg_1",
            ),
            ScriptedModel.Step.Tool("browse_probe", JSONObject(), id = "call_probe"),
            ScriptedModel.Step.Tool(
                "send_message",
                JSONObject().put("text", "TM271: 30 of 50,\nTM470: 49 of 50"),
                id = "msg_2",
            ),
            ScriptedModel.Step.Stop,
        )
        val probe = TestTool("browse_probe") { _, _ ->
            gate.await()
            ToolResult(true, JSONObject())
        }
        val vm = viewModel(model = model, toolFactory = { _, _ -> listOf(probe) })

        vm.send("check my grades")

        val live = vm.state.value
        assertEquals(listOf("user", "assistant"), live.transcript.map { it.role })
        assertEquals("on it.", live.transcript.last().content)
        assertEquals(strawberryId(), live.transcript.last().senderAgentId)
        assertTrue(live.isRunning)
        assertTrue(
            live.feed.none {
                it is FeedItem.ToolStarted && it.name == "send_message"
            },
        )

        gate.complete(Unit)
        val done = vm.await { !it.isRunning }

        assertEquals(
            listOf("check my grades", "on it.", "TM271: 30 of 50,\nTM470: 49 of 50"),
            done.transcript.map { it.content },
        )
        assertEquals(listOf("user", "assistant", "assistant"), done.transcript.map { it.role })
        assertTrue(
            done.feed.none {
                (it is FeedItem.ToolStarted && it.name == "send_message") ||
                    (it is FeedItem.ToolFinished && it.name == "send_message")
            },
        )
    }

    @Test
    fun `stop aborts and feed shows aborted`() {
        val assist = FakeAssist()
        val model = ScriptedModel(ScriptedModel.Step.Tool("browse_probe", JSONObject(), id = "call_1"))
        val vm = viewModel(
            assist = assist,
            model = model,
            toolFactory = { gateway, _ ->
                listOf(
                    TestTool("browse_probe") { _, ctx ->
                        ctx.emit(ActivityEvent.Searching("rust browsers"))
                        gateway.request(url)
                        ToolResult(true, JSONObject())
                    },
                )
            },
        )

        vm.send("find rust browsers")
        assertEquals(AssistRequest(url), vm.state.value.assistRequest)
        assertTrue(vm.state.value.isRunning)

        vm.stop()

        val state = vm.await { it.feed.lastOrNull() == FeedItem.Aborted }
        assertEquals(
            listOf(FeedItem.Searching("rust browsers"), FeedItem.Aborted),
            state.feed.filter { it is FeedItem.Searching || it is FeedItem.Aborted },
        )
        assertFalse(state.isRunning)
        assertNull(state.assistRequest)
        assertNull(assist.pending.value)
    }

    @Test
    fun `stop cancels a held-open stream and the next send runs clean`() {
        HeldOpenStream().use { stream ->
            var calls = 0
            val firstReturned = CompletableDeferred<Unit>()
            val model = LambdaChatModel { _, onEvent ->
                when (calls++) {
                    0 -> {
                        try {
                            GoApiClient(stream.url, "test-key").streamChat(
                                ChatRequest(
                                    "deepseek-v4-flash",
                                    listOf(ChatMessage("user", "first")),
                                    JSONArray(),
                                ),
                            ) { event ->
                                if (event is StreamEvent.TextDelta) onEvent(event)
                            }.content
                        } finally {
                            firstReturned.complete(Unit)
                        }
                        ChatResult("", emptyList())
                    }
                    1 -> sendMessageResult("fresh answer")
                    else -> ChatResult("", emptyList())
                }
            }
            val vm = viewModel(model = model)

            vm.send("first")
            assertEquals("partial", vm.await { it.answer == "partial" }.answer)
            assertTrue(vm.state.value.isRunning)

            vm.stop()

            assertFalse("stop is immediate", vm.state.value.isRunning)
            assertEquals(listOf(FeedItem.Aborted), vm.state.value.feed)
            runBlocking { withTimeout(5_000) { firstReturned.await() } }
            assertEquals(listOf(FeedItem.Aborted), vm.state.value.feed)

            vm.send("second")

            val done = vm.await { it.answer == "fresh answer" && !it.isRunning }
            assertEquals("fresh answer", done.answer)
            assertEquals(2, done.transcript.count { it.role == "user" })
            assertTrue(done.feed.none { it == FeedItem.Aborted })
        }
    }

    @Test
    fun `stopped run finishing late cannot overwrite the next run`() {
        val gate = CompletableDeferred<Unit>()
        var runs = 0
        val model = LambdaChatModel { _, onEvent ->
            when (++runs) {
                1 -> {
                    withContext(NonCancellable) {
                        gate.await()
                        onEvent(StreamEvent.TextDelta("late"))
                    }
                    ChatResult("old answer", emptyList())
                }
                2 -> sendMessageResult("new answer")
                else -> ChatResult("", emptyList())
            }
        }
        val vm = viewModel(model = model)

        vm.send("first")
        vm.stop()
        vm.send("second")
        gate.complete(Unit)

        val state = vm.await { it.answer == "new answer" && !it.isRunning }
        assertEquals("new answer", state.answer)
        assertEquals(2, state.transcript.count { it.role == "user" })
        assertEquals(
            "new answer",
            state.transcript.filter { it.role == "assistant" }.last().content,
        )
    }

    @Test
    fun `pending assist survives opening another chat`() {
        val store = ChatStore(app)
        val assist = FakeAssist()
        val model = ScriptedModel(ScriptedModel.Step.Tool("browse_probe", JSONObject(), id = "call_1"))
        val vm = viewModel(
            assist = assist,
            store = store,
            model = model,
            toolFactory = { gateway, _ ->
                listOf(
                    TestTool("browse_probe") { _, _ ->
                        gateway.request(url)
                        ToolResult(true, JSONObject())
                    },
                )
            },
        )

        vm.send("open the stuck page")
        vm.await { it.assistRequest == AssistRequest(url) }

        vm.open(store.newChat())

        assertEquals(AssistRequest(url), vm.state.value.assistRequest)
        vm.stop()
    }

    @Test
    fun `assist request suspends and tap resumes`() {
        val assist = FakeAssist()
        val model = ScriptedModel(
            ScriptedModel.Step.Tool("browse_probe", JSONObject(), id = "call_1"),
            ScriptedModel.Step.Answer("cleared the wall"),
        )
        val vm = viewModel(
            assist = assist,
            model = model,
            toolFactory = { gateway, _ ->
                listOf(
                    TestTool("browse_probe") { _, ctx ->
                        if (gateway.request(url)) ctx.emit(ActivityEvent.Resumed(url))
                        ToolResult(true, JSONObject())
                    },
                )
            },
        )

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
    fun `second send passes prior turns as history`() {
        val store = ChatStore(app)
        val model = ScriptedModel(
            ScriptedModel.Step.Answer("answer 1"),
            ScriptedModel.Step.Answer("answer 2"),
        )
        val vm = viewModel(store = store, model = model)

        vm.setModel("glm-5.3")
        vm.send("first")
        vm.await { it.answer == "answer 1" && !it.isRunning }
        store.saveMessage(store.summaries().single().id, "tool", "{}")
        vm.send("second")
        vm.await { it.answer == "answer 2" && !it.isRunning }

        assertEquals(listOf("glm-5.3", "glm-5.3"), model.requests.map { it.model })
        val firstMessages = model.requests[0].messages
        assertEquals("first", firstMessages.last().content)
        val secondMessages = model.requests[1].messages
        assertTrue(secondMessages.any { it.role == "user" && it.content == "first" })
        assertTrue(secondMessages.any { it.role == "assistant" && it.content == "answer 1" })
        assertEquals("second", secondMessages.last().content)
        assertTrue(secondMessages.none { it.role == "tool" })
    }

    @Test
    fun `interacting events set the auto-open browse url and land in the feed`() {
        val tool = TestTool("browse_probe") { _, ctx ->
            ctx.emit(ActivityEvent.Interacting("https://shop.example/reviews", "scroll_down"))
            awaitCancellation()
        }
        val model = ScriptedModel(ScriptedModel.Step.Tool("browse_probe", JSONObject(), id = "call_1"))
        val vm = viewModel(model = model, toolFactory = { _, _ -> listOf(tool) })

        vm.send("load the reviews")

        val state = vm.state.value
        assertEquals("https://shop.example/reviews", state.interactUrl)
        assertTrue(state.feed.any { it is FeedItem.Interacting })
    }

    @Test
    fun `a new run clears the previous interact url`() {
        var calls = 0
        val model = LambdaChatModel { _, _ ->
            when (calls++) {
                0 -> ChatResult(
                    "",
                    listOf(PendingToolCall(0, "call_1", "browse_probe", "{}")),
                )
                1 -> sendMessageResult("done")
                else -> ChatResult("", emptyList())
            }
        }
        val tool = TestTool("browse_probe") { _, ctx ->
            ctx.emit(ActivityEvent.Interacting("https://shop.example/reviews", "click"))
            awaitCancellation()
        }
        val vm = viewModel(model = model, toolFactory = { _, _ -> listOf(tool) })
        vm.send("load the reviews")
        assertEquals("https://shop.example/reviews", vm.state.value.interactUrl)
        vm.stop()

        vm.send("again")

        val state = vm.await { it.answer == "done" && !it.isRunning }
        assertEquals(null, state.interactUrl)
    }

    @Test
    fun `run start time is recorded while running and cleared on stop`() {
        val model = LambdaChatModel { _, _ -> awaitCancellation() }
        val vm = viewModel(model = model)

        vm.send("go")
        assertTrue("run start is recorded for the timer", vm.state.value.runStartedAt > 0L)

        vm.stop()
        assertEquals(0L, vm.state.value.runStartedAt)
    }

    @Test
    fun `web search finish carries the real hit count`() {
        val results = JSONArray().apply {
            repeat(3) { put(JSONObject().put("title", "hit $it")) }
        }
        val searchTool = TestTool("web_search") { _, _ ->
            ToolResult(true, JSONObject().put("results", results))
        }
        val model = ScriptedModel(
            ScriptedModel.Step.Tool("web_search", JSONObject().put("query", "keyboards"), id = "call_1"),
            ScriptedModel.Step.Answer("answer"),
        )
        val vm = viewModel(model = model, toolFactory = { _, _ -> listOf(searchTool) })

        vm.send("find keyboards")

        assertEquals(
            FeedItem.ToolFinished("web_search", true, 3),
            vm.state.value.feed.single { it is FeedItem.ToolFinished },
        )
    }
}

package ai.strawberry.ui.chat

import ai.strawberry.agent.ActivityEvent
import ai.strawberry.agent.LoopEvent
import ai.strawberry.agent.ToolResult
import ai.strawberry.assist.AssistRequest
import ai.strawberry.net.ChatMessage
import ai.strawberry.net.ChatRequest
import ai.strawberry.net.GoApiClient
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
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ChatViewModelTest : ChatViewModelTestBase() {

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
    fun `tool call preamble is cleared before the final answer streams`() {
        val gate = CompletableDeferred<Unit>()
        val vm = viewModel { _ ->
            AgentRunner { _, _, _, emit ->
                emit(LoopEvent.AnswerDelta("Let me look that up."))
                emit(LoopEvent.ToolStarted("visit", JSONObject().put("url", "https://a.example")))
                emit(LoopEvent.ToolFinished(ToolResult(true, JSONObject())))
                gate.await()
                emit(LoopEvent.AnswerDelta("Final answer."))
                "Final answer."
            }
        }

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
    fun `stop cancels a held-open stream and the next send runs clean`() {
        HeldOpenStream().use { stream ->
            var runs = 0
            val firstReturned = CompletableDeferred<Unit>()
            val vm = viewModel { _ ->
                AgentRunner { _, _, _, emit ->
                    if (++runs == 1) {
                        try {
                            GoApiClient(stream.url, "test-key").streamChat(
                                ChatRequest("deepseek-v4-flash", listOf(ChatMessage("user", "first")), JSONArray()),
                            ) { event ->
                                if (event is StreamEvent.TextDelta) emit(LoopEvent.AnswerDelta(event.text))
                            }.content
                        } finally {
                            firstReturned.complete(Unit)
                        }
                    } else {
                        "fresh answer"
                    }
                }
            }

            vm.send("first")
            assertEquals("partial", vm.await { it.answer == "partial" }.answer)
            assertTrue(vm.state.value.isRunning)

            vm.stop()

            assertFalse("stop is immediate", vm.state.value.isRunning)
            assertEquals(listOf(FeedItem.Aborted), vm.state.value.feed)
            // Before the fix the coroutine stayed suspended until the server closed the stream.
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
        val vm = viewModel { _ ->
            AgentRunner { _, _, _, emit ->
                if (++runs == 1) {
                    // Simulate a runner that does not observe cancellation until later.
                    withContext(NonCancellable) {
                        gate.await()
                        emit(LoopEvent.AnswerDelta("late"))
                        "old answer"
                    }
                } else {
                    "new answer"
                }
            }
        }

        vm.send("first")
        vm.stop()
        vm.send("second")
        gate.complete(Unit)

        val state = vm.state.value
        assertEquals("new answer", state.answer)
        assertEquals(emptyList<FeedItem>(), state.feed)
        assertEquals(2, state.transcript.count { it.role == "user" })
        assertEquals(listOf("new answer"), state.transcript.filter { it.role == "assistant" }.map { it.content })
    }

    @Test
    fun `pending assist survives opening another chat`() {
        val store = ChatStore(RuntimeEnvironment.getApplication())
        val assist = FakeAssist()
        val vm = viewModel(assist = assist, store = store) { gateway ->
            AgentRunner { _, _, _, _ ->
                gateway.request(url)
                "resumed"
            }
        }

        vm.send("open the stuck page")
        assertEquals(AssistRequest(url), vm.state.value.assistRequest)

        vm.open(store.newChat())

        assertEquals(AssistRequest(url), vm.state.value.assistRequest)
        vm.stop()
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
    fun `second send passes prior turns as history`() {
        val store = ChatStore(RuntimeEnvironment.getApplication())
        val models = mutableListOf<String>()
        val turns = mutableListOf<ChatMessage>()
        val histories = mutableListOf<List<ChatMessage>>()
        val vm = viewModel(store = store) { _ ->
            AgentRunner { model, turn, history, _ ->
                models += model
                turns += turn
                histories += history
                "answer ${turns.size}"
            }
        }

        vm.setModel("glm-5.3")
        vm.send("first")
        store.saveMessage(store.summaries().single().id, "tool", "{}")
        vm.send("second")

        assertEquals(listOf("glm-5.3", "glm-5.3"), models)
        assertEquals(emptyList<ChatMessage>(), histories[0])
        assertEquals(
            listOf(ChatMessage("user", "first"), ChatMessage("assistant", "answer 1")),
            histories[1],
        )
        assertEquals(ChatMessage("user", "second"), turns[1])
    }

    @Test
    fun `interacting events set the auto-open browse url and land in the feed`() {
        val vm = viewModel { _ ->
            AgentRunner { _, _, _, emit ->
                emit(ActivityEvent.Interacting("https://shop.example/reviews", "scroll_down"))
                awaitCancellation()
            }
        }

        vm.send("load the reviews")

        val state = vm.state.value
        assertEquals("https://shop.example/reviews", state.interactUrl)
        assertTrue(state.feed.any { it is FeedItem.Interacting })
    }

    @Test
    fun `a new run clears the previous interact url`() {
        var calls = 0
        val vm = viewModel { _ ->
            AgentRunner { _, _, _, emit ->
                if (calls++ == 0) {
                    emit(ActivityEvent.Interacting("https://shop.example/reviews", "click"))
                    awaitCancellation()
                } else {
                    "done"
                }
            }
        }
        vm.send("load the reviews")
        vm.stop()

        vm.send("again")

        assertEquals(null, vm.state.value.interactUrl)
    }

    @Test
    fun `run start time is recorded while running and cleared on stop`() {
        val vm = viewModel { _ -> AgentRunner { _, _, _, _ -> awaitCancellation() } }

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
        val vm = viewModel { _ ->
            AgentRunner { _, _, _, emit ->
                emit(LoopEvent.ToolStarted("web_search", JSONObject()))
                emit(LoopEvent.ToolFinished(ToolResult(true, JSONObject().put("results", results))))
                "answer"
            }
        }

        vm.send("find keyboards")

        assertEquals(
            FeedItem.ToolFinished("web_search", true, 3),
            vm.state.value.feed.single { it is FeedItem.ToolFinished },
        )
    }
}

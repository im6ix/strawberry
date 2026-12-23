package ai.strawberry.ui.chat

import ai.strawberry.agent.ActivityEvent
import ai.strawberry.agent.AgentLoop
import ai.strawberry.agent.LoopEvent
import ai.strawberry.agent.RunContext
import ai.strawberry.agent.Tool
import ai.strawberry.agent.ToolRegistry
import ai.strawberry.agent.ToolResult
import ai.strawberry.assist.AssistRequest
import ai.strawberry.browse.AssistGateway
import ai.strawberry.net.ChatMessage
import ai.strawberry.net.ChatRequest
import ai.strawberry.net.ChatResult
import ai.strawberry.net.GoApiClient
import ai.strawberry.net.ModelCatalog
import ai.strawberry.net.PendingToolCall
import ai.strawberry.net.StreamEvent
import ai.strawberry.store.ChatStore
import ai.strawberry.store.StoredMessage
import android.util.Base64
import java.io.File
import java.io.IOException
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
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
        store: ChatStore = ChatStore(RuntimeEnvironment.getApplication()),
        defaultModel: () -> String = { ModelCatalog.defaultId },
        runner: (AssistGateway) -> AgentRunner,
    ): ChatViewModel = ChatViewModel(
        store = store,
        newRunner = runner,
        assist = assist,
        scope = scope,
        defaultModel = defaultModel,
    )

    private fun strawberryId(): Long =
        ChatStore(RuntimeEnvironment.getApplication()).strawberryAgentId()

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
    fun `step cap forces done`() {
        val client = AlwaysToolClient()
        val vm = viewModel { _ ->
            AgentRunner { _, turn, history, emit ->
                AgentLoop(client, ToolRegistry(listOf(EchoTool()))).run("test-model", turn, history, emit)
            }
        }

        vm.send("keep visiting")

        val state = vm.state.value
        assertEquals(
            AgentLoop.DEFAULT_MAX_TOOL_CALLS,
            state.feed.count { it is FeedItem.ToolFinished },
        )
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
    fun `open loads transcript without starting a run`() {
        val store = ChatStore(RuntimeEnvironment.getApplication())
        val chat = store.newChat()
        store.saveMessage(chat, "user", "hello")
        store.saveMessage(chat, "assistant", "hi there")
        var built = 0
        val vm = viewModel(store = store) { _ ->
            built++
            AgentRunner { _, _, _, _ -> "unused" }
        }

        vm.open(chat)

        assertEquals(
            listOf(StoredMessage("user", "hello"), StoredMessage("assistant", "hi there")),
            vm.state.value.transcript,
        )
        assertFalse(vm.state.value.isRunning)
        assertEquals(0, built)
    }

    @Test
    fun `reopening the active chat keeps its live run state`() {
        val store = ChatStore(RuntimeEnvironment.getApplication())
        val gate = CompletableDeferred<Unit>()
        val vm = viewModel(store = store) { _ ->
            AgentRunner { _, _, _, emit ->
                emit(ActivityEvent.Searching("keyboards"))
                gate.await()
                "done"
            }
        }

        vm.send("find keyboards")
        vm.open(vm.state.value.chatId!!)

        assertTrue(vm.state.value.isRunning)
        assertEquals(listOf(FeedItem.Searching("keyboards")), vm.state.value.feed)

        gate.complete(Unit)
        vm.await { !it.isRunning }
    }

    @Test
    fun `new chat clears view state without cancelling the run`() {
        val store = ChatStore(RuntimeEnvironment.getApplication())
        val drain = CompletableDeferred<Unit>()
        val histories = mutableListOf<List<ChatMessage>>()
        var started = false
        val vm = viewModel(store = store) { _ ->
            AgentRunner { _, _, history, _ ->
                started = true
                histories += history
                drain.await()
                "old answer"
            }
        }

        vm.send("old question")
        assertTrue(started)
        val oldChat = store.summaries().single().id

        vm.newChat()

        val reset = vm.state.value
        assertEquals(emptyList<StoredMessage>(), reset.transcript)
        assertEquals("", reset.answer)
        assertEquals(emptyList<FeedItem>(), reset.feed)
        assertNull(reset.assistRequest)
        assertTrue(reset.isRunning)
        assertEquals(1, store.summaries().size)

        drain.complete(Unit)
        val finished = vm.await { !it.isRunning }
        assertEquals(emptyList<StoredMessage>(), finished.transcript)
        assertEquals("", finished.answer)
        assertEquals(
            listOf(
                StoredMessage("user", "old question"),
                StoredMessage("assistant", "old answer", senderAgentId = store.strawberryAgentId()),
            ),
            store.messages(oldChat),
        )

        vm.send("fresh question")
        assertEquals(emptyList<ChatMessage>(), histories.last())
        assertEquals(2, store.summaries().size)
    }

    @Test
    fun `stale run completion does not leak into the opened chat`() {
        val store = ChatStore(RuntimeEnvironment.getApplication())
        val drain = CompletableDeferred<Unit>()
        var started = false
        val vm = viewModel(store = store) { _ ->
            AgentRunner { _, _, _, emit ->
                started = true
                emit(LoopEvent.AnswerDelta("partial"))
                emit(ActivityEvent.Searching("question A"))
                drain.await()
                emit(ActivityEvent.Searching("stale"))
                "A answer"
            }
        }

        vm.send("question A")
        assertTrue(started)
        val chatA = store.summaries().single().id
        val chatB = store.newChat()

        vm.open(chatB)

        assertEquals("", vm.state.value.answer)
        assertEquals(emptyList<FeedItem>(), vm.state.value.feed)
        assertEquals(emptyList<StoredMessage>(), vm.state.value.transcript)

        drain.complete(Unit)

        val state = vm.await { !it.isRunning }
        assertEquals("", state.answer)
        assertEquals(emptyList<FeedItem>(), state.feed)
        assertEquals(emptyList<StoredMessage>(), state.transcript)
        assertEquals(
            listOf(
                StoredMessage("user", "question A"),
                StoredMessage("assistant", "A answer", senderAgentId = store.strawberryAgentId()),
            ),
            store.messages(chatA),
        )
        assertEquals(emptyList<StoredMessage>(), store.messages(chatB))
    }

    @Test
    fun `attachment is stored encoded for the current turn and later history uses a placeholder`() {
        val app = RuntimeEnvironment.getApplication()
        val bytes = byteArrayOf(1, 2, 3, 4, 5)
        val file = File(app.filesDir, "attachment-${System.nanoTime()}.jpg")
        file.writeBytes(bytes)
        val expected = Base64.encodeToString(bytes, Base64.NO_WRAP)
        val store = ChatStore(app)
        val turns = mutableListOf<ChatMessage>()
        val histories = mutableListOf<List<ChatMessage>>()
        val vm = viewModel(store = store) { _ ->
            AgentRunner { _, turn, history, _ ->
                turns += turn
                histories += history
                "seen"
            }
        }

        vm.send("describe this", listOf(StoredAttachment(file.absolutePath, "image/jpeg")))

        assertEquals(listOf(expected), turns[0].images)
        val chat = store.summaries().single().id
        assertEquals(
            listOf(
                StoredMessage("user", "describe this", file.absolutePath, "image/jpeg"),
                StoredMessage("assistant", "seen", senderAgentId = store.strawberryAgentId()),
            ),
            store.messages(chat),
        )

        vm.send("and again")

        assertTrue(histories[1].first().images.isEmpty())
        assertEquals("describe this\n[image]", histories[1].first().content)
    }

    @Test
    fun `deleteMessage removes exactly the indexed duplicate row and its image`() {
        val app = RuntimeEnvironment.getApplication()
        val first = File(app.filesDir, "first-${System.nanoTime()}.jpg").apply { writeBytes(byteArrayOf(1)) }
        val second = File(app.filesDir, "second-${System.nanoTime()}.jpg").apply { writeBytes(byteArrayOf(2)) }
        val store = ChatStore(app)
        val chat = store.newChat()
        store.saveMessage(chat, "user", "duplicate", first.absolutePath, "image/jpeg")
        store.saveMessage(chat, "user", "duplicate", second.absolutePath, "image/jpeg")
        store.saveMessage(chat, "assistant", "answer")
        val vm = viewModel(store = store) { AgentRunner { _, _, _, _ -> "unused" } }
        vm.open(chat)

        vm.deleteMessage(chat, 1)

        assertTrue("untouched duplicate image stays", first.exists())
        assertFalse("deleted row's image is removed", second.exists())
        assertEquals(
            listOf(
                StoredMessage("user", "duplicate", first.absolutePath, "image/jpeg"),
                StoredMessage("assistant", "answer"),
            ),
            store.messages(chat),
        )
        assertEquals(
            listOf(
                StoredMessage("user", "duplicate", first.absolutePath, "image/jpeg"),
                StoredMessage("assistant", "answer"),
            ),
            vm.state.value.transcript,
        )
    }

    @Test
    fun `editMessage purges the thread from the edited message onward`() {
        val store = ChatStore(RuntimeEnvironment.getApplication())
        val chat = store.newChat()
        store.saveMessage(chat, "user", "first question")
        store.saveMessage(chat, "assistant", "first answer")
        store.saveMessage(chat, "user", "second question")
        store.saveMessage(chat, "assistant", "second answer")
        val vm = viewModel(store = store) { AgentRunner { _, _, _, _ -> "unused" } }
        vm.open(chat)

        vm.editMessage(2)

        assertEquals(
            listOf(StoredMessage("user", "first question"), StoredMessage("assistant", "first answer")),
            store.messages(chat),
        )
        assertEquals(
            listOf(StoredMessage("user", "first question"), StoredMessage("assistant", "first answer")),
            vm.state.value.transcript,
        )
    }

    @Test
    fun `editMessage on a duplicate prompt purges from that occurrence only`() {
        val store = ChatStore(RuntimeEnvironment.getApplication())
        val chat = store.newChat()
        store.saveMessage(chat, "user", "same question")
        store.saveMessage(chat, "assistant", "first answer")
        store.saveMessage(chat, "user", "same question")
        store.saveMessage(chat, "assistant", "second answer")
        val vm = viewModel(store = store) { AgentRunner { _, _, _, _ -> "unused" } }
        vm.open(chat)

        vm.editMessage(2)

        assertEquals(
            listOf(StoredMessage("user", "same question"), StoredMessage("assistant", "first answer")),
            store.messages(chat),
        )
        assertEquals(store.messages(chat), vm.state.value.transcript)
    }

    @Test
    fun `editMessage stops an in-flight run before purging`() {
        val store = ChatStore(RuntimeEnvironment.getApplication())
        val chat = store.newChat()
        store.saveMessage(chat, "user", "first question")
        store.saveMessage(chat, "assistant", "first answer")
        store.saveMessage(chat, "user", "second question")
        val vm = viewModel(store = store) { _ ->
            AgentRunner { _, _, _, _ -> awaitCancellation() }
        }
        vm.open(chat)
        vm.send("second question")

        vm.editMessage(2)

        assertFalse(vm.state.value.isRunning)
        assertEquals(
            listOf(StoredMessage("user", "first question"), StoredMessage("assistant", "first answer")),
            vm.state.value.transcript,
        )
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
    fun `recheck continues the same chat with a browser follow-up turn`() {
        val store = ChatStore(RuntimeEnvironment.getApplication())
        val chat = store.newChat()
        store.saveMessage(chat, "user", "read the members page")
        store.saveMessage(chat, "assistant", "That page needs a login.")
        val turns = mutableListOf<ChatMessage>()
        val histories = mutableListOf<List<ChatMessage>>()
        val vm = viewModel(store = store) { _ ->
            AgentRunner { _, turn, history, _ ->
                turns += turn
                histories += history
                "Checked it after login."
            }
        }
        vm.open(chat)

        vm.recheck("https://site.example/members")

        assertEquals(1, turns.size)
        assertTrue(turns.single().content.contains("https://site.example/members"))
        assertEquals(
            listOf(
                ChatMessage("user", "read the members page"),
                ChatMessage("assistant", "That page needs a login."),
            ),
            histories.single(),
        )
        assertEquals("Checked it after login.", vm.state.value.answer)
        assertEquals(4, store.messages(chat).size)
        assertEquals(chat, vm.state.value.chatId)
    }

    @Test
    fun `clearing history resets the live chat and stops an active run`() {
        val store = ChatStore(RuntimeEnvironment.getApplication())
        val chat = store.newChat()
        store.saveMessage(chat, "user", "old question")
        store.saveMessage(chat, "assistant", "old answer")
        val vm = viewModel(store = store) { _ ->
            AgentRunner { _, _, _, _ -> awaitCancellation() }
        }
        vm.open(chat)
        vm.send("active question")
        assertTrue(vm.state.value.isRunning)

        vm.clearHistory()

        assertTrue(store.summaries().isEmpty())
        val state = vm.state.value
        assertFalse(state.isRunning)
        assertNull(state.chatId)
        assertEquals("", state.answer)
        assertTrue(state.transcript.isEmpty())
        assertTrue(state.feed.isEmpty())
        assertNull(state.assistRequest)
        assertNull(state.interactUrl)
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
    fun `second send starts a fresh feed`() {
        var runs = 0
        val vm = viewModel { _ ->
            AgentRunner { _, _, _, emit ->
                runs++
                emit(ActivityEvent.Searching("query $runs"))
                "answer $runs"
            }
        }

        vm.send("one")
        assertEquals(listOf(FeedItem.Searching("query 1")), vm.state.value.feed)

        vm.send("two")
        assertEquals(listOf(FeedItem.Searching("query 2")), vm.state.value.feed)
    }

    @Test
    fun `stored default model seeds the session and new chats`() {
        val models = mutableListOf<String>()
        val vm = viewModel(defaultModel = { "kimi-k3" }) { _ ->
            AgentRunner { model, _, _, _ ->
                models += model
                "ok"
            }
        }

        assertEquals("kimi-k3", vm.state.value.modelId)

        vm.setModel("glm-5.3")
        assertEquals("glm-5.3", vm.state.value.modelId)

        vm.newChat()
        assertEquals("kimi-k3", vm.state.value.modelId)

        vm.send("fresh chat")
        assertEquals(listOf("kimi-k3"), models)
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

    @Test
    fun `refreshFromStore refreshes the open matching chat only`() {
        val store = ChatStore(RuntimeEnvironment.getApplication())
        val chat = store.newChat()
        val other = store.newChat()
        val vm = viewModel(store = store) { _ -> AgentRunner { _, _, _, _ -> "unused" } }
        vm.open(chat)
        assertTrue(vm.state.value.transcript.isEmpty())

        store.saveMessage(chat, "assistant", "background update")
        vm.refreshFromStore(other)
        assertTrue(vm.state.value.transcript.isEmpty())

        vm.refreshFromStore(chat)
        assertEquals(
            listOf(StoredMessage("assistant", "background update")),
            vm.state.value.transcript,
        )
    }

    @Test
    fun `opening a deleted chat is ignored and send never writes orphan messages`() {
        val store = ChatStore(RuntimeEnvironment.getApplication())
        store.clearAll()
        val vm = viewModel(store = store) { _ -> AgentRunner { _, _, _, _ -> "ok" } }

        vm.open(9999L)
        assertNull(vm.state.value.chatId)

        val chat = store.newChat()
        vm.open(chat)
        store.clearAll()
        vm.send("after external clear")

        val state = vm.await { !it.isRunning }
        assertTrue(state.chatId != null && state.chatId != chat)
        val summaries = store.summaries()
        assertEquals(1, summaries.size)
        assertEquals(listOf("user", "assistant"), store.messages(summaries.single().id).map { it.role })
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

        override fun continueAfterHuman() {
            waiter?.complete(true)
        }

        override fun cancel() {
            waiter?.complete(false)
        }
    }

    /**
     * Minimal SSE server that sends one delta then leaves the response open (no [DONE], no
     * Content-Length), so an abort must actually close the socket for the client to return.
     */
    private class HeldOpenStream : AutoCloseable {
        private val server = ServerSocket(0)
        private val finished = CountDownLatch(1)
        @Volatile private var accepted: Socket? = null

        val url = "http://127.0.0.1:${server.localPort}/v1/chat/completions"

        private val worker = thread(name = "held-open-stream", isDaemon = true) {
            try {
                server.accept().use { socket ->
                    accepted = socket
                    val reader = socket.getInputStream().bufferedReader(Charsets.ISO_8859_1)
                    while (true) {
                        val line = reader.readLine() ?: break
                        if (line.isEmpty()) break
                    }
                    val out = socket.getOutputStream()
                    out.write(
                        (
                            "HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\n\r\n" +
                                """data: {"choices":[{"delta":{"content":"partial"}}]}""" + "\n\n"
                            ).toByteArray(),
                    )
                    out.flush()
                    // Hold the body open until the client cancels and closes its end.
                    while (socket.getInputStream().read() >= 0) Unit
                }
            } catch (_: IOException) {
            } finally {
                finished.countDown()
            }
        }

        override fun close() {
            runCatching { server.close() }
            runCatching { accepted?.close() }
            finished.await(5, TimeUnit.SECONDS)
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

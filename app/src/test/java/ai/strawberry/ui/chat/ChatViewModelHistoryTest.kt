package ai.strawberry.ui.chat

import ai.strawberry.agent.ActivityEvent
import ai.strawberry.agent.LoopEvent
import ai.strawberry.agent.ToolResult
import ai.strawberry.assist.AssistRequest
import ai.strawberry.net.ChatMessage
import ai.strawberry.net.ChatRequest
import ai.strawberry.net.ChatResult
import ai.strawberry.net.GoApiClient
import ai.strawberry.net.StreamEvent
import ai.strawberry.store.ChatStore
import ai.strawberry.store.StoredMessage
import android.util.Base64
import java.io.File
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
class ChatViewModelHistoryTest : ChatViewModelTestBase() {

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
    fun `clearing local history before store clear stops the run without touching rows`() {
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

        vm.clearLocalHistoryBeforeStoreClear()

        assertFalse(vm.state.value.isRunning)
        assertNull(vm.state.value.chatId)
        assertTrue(vm.state.value.transcript.isEmpty())
        assertEquals(3, store.messages(chat).size)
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
}

package ai.strawberry.ui.chat

import ai.strawberry.agent.ActivityEvent
import ai.strawberry.agent.ScriptedModel
import ai.strawberry.agent.ToolResult
import ai.strawberry.net.ChatResult
import ai.strawberry.net.PendingToolCall
import ai.strawberry.net.StreamEvent
import ai.strawberry.store.ChatStore
import ai.strawberry.store.StoredMessage
import android.util.Base64
import java.io.File
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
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
        val store = ChatStore(app)
        val chat = store.newChat()
        store.saveMessage(chat, "user", "hello")
        store.saveMessage(chat, "assistant", "hi there")
        val model = ScriptedModel()
        val vm = viewModel(store = store, model = model)

        vm.open(chat)

        assertEquals(
            listOf(StoredMessage("user", "hello"), StoredMessage("assistant", "hi there")),
            vm.state.value.transcript,
        )
        assertFalse(vm.state.value.isRunning)
        assertTrue(model.requests.isEmpty())
    }

    @Test
    fun `reopening the active chat keeps its live run state`() {
        val store = ChatStore(app)
        val gate = CompletableDeferred<Unit>()
        val model = ScriptedModel(
            ScriptedModel.Step.Tool("browse_probe", JSONObject(), id = "call_1"),
            ScriptedModel.Step.Answer("done"),
        )
        val tool = TestTool("browse_probe") { _, ctx ->
            ctx.emit(ActivityEvent.Searching("keyboards"))
            gate.await()
            ToolResult(true, JSONObject())
        }
        val vm = viewModel(store = store, model = model, toolFactory = { _, _ -> listOf(tool) })

        vm.send("find keyboards")
        vm.await { it.feed.any { it is FeedItem.Searching } }
        vm.open(vm.state.value.chatId!!)

        assertTrue(vm.state.value.isRunning)
        assertTrue(vm.state.value.feed.contains(FeedItem.Searching("keyboards")))

        gate.complete(Unit)
        vm.await { !it.isRunning && it.answer == "done" }
    }

    @Test
    fun `new chat clears view state without cancelling the run`() {
        val store = ChatStore(app)
        val drain = CompletableDeferred<Unit>()
        val prompts = mutableListOf<String>()
        var calls = 0
        val model = LambdaChatModel { request, _ ->
            when (calls++) {
                0 -> {
                    prompts += request.messages.last().content
                    drain.await()
                    sendMessageResult("old answer")
                }
                1 -> ChatResult("", emptyList())
                2 -> {
                    prompts += request.messages.last().content
                    sendMessageResult("fresh answer")
                }
                else -> ChatResult("", emptyList())
            }
        }
        val vm = viewModel(store = store, model = model)

        vm.send("old question")
        vm.await { it.isRunning }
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
        vm.await { !it.isRunning && it.answer == "fresh answer" }
        assertEquals(listOf("old question", "fresh question"), prompts)
        assertEquals(
            listOf(
                StoredMessage("user", "old question"),
                StoredMessage("assistant", "old answer", senderAgentId = store.strawberryAgentId()),
                StoredMessage("user", "fresh question"),
                StoredMessage("assistant", "fresh answer", senderAgentId = store.strawberryAgentId()),
            ),
            store.messages(oldChat),
        )
    }

    @Test
    fun `stale run completion does not leak into the opened chat`() {
        val store = ChatStore(app)
        val drain = CompletableDeferred<Unit>()
        var calls = 0
        val model = LambdaChatModel { _, _ ->
            when (calls++) {
                0 -> ChatResult("", listOf(PendingToolCall(0, "call_1", "browse_probe", "{}")))
                1 -> sendMessageResult("A answer")
                else -> ChatResult("", emptyList())
            }
        }
        val tool = TestTool("browse_probe") { _, ctx ->
            ctx.emit(ActivityEvent.Searching("question A"))
            drain.await()
            ctx.emit(ActivityEvent.Searching("stale"))
            ToolResult(true, JSONObject())
        }
        val vm = viewModel(store = store, model = model, toolFactory = { _, _ -> listOf(tool) })

        vm.send("question A")
        vm.await { it.feed.contains(FeedItem.Searching("question A")) }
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
        val model = ScriptedModel(
            ScriptedModel.Step.Answer("seen"),
            ScriptedModel.Step.Answer("and again"),
        )
        val vm = viewModel(store = store, model = model)

        vm.send("describe this", listOf(StoredAttachment(file.absolutePath, "image/jpeg")))
        vm.await { it.answer == "seen" && !it.isRunning }

        val firstTurn = model.requests[0].messages.last()
        assertEquals(listOf(expected), firstTurn.images)
        val chat = store.summaries().single().id
        assertEquals(
            listOf(
                StoredMessage("user", "describe this", file.absolutePath, "image/jpeg"),
                StoredMessage("assistant", "seen", senderAgentId = store.strawberryAgentId()),
            ),
            store.messages(chat),
        )

        vm.send("and again")
        vm.await { it.answer == "and again" && !it.isRunning }

        val historyImage = model.requests[1].messages.single { it.content == "describe this\n[image]" }
        assertTrue(historyImage.images.isEmpty())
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
        val vm = viewModel(store = store, model = ScriptedModel())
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
        val store = ChatStore(app)
        val chat = store.newChat()
        store.saveMessage(chat, "user", "first question")
        store.saveMessage(chat, "assistant", "first answer")
        store.saveMessage(chat, "user", "second question")
        store.saveMessage(chat, "assistant", "second answer")
        val vm = viewModel(store = store, model = ScriptedModel())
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
        val store = ChatStore(app)
        val chat = store.newChat()
        store.saveMessage(chat, "user", "first question")
        store.saveMessage(chat, "assistant", "first answer")
        store.saveMessage(chat, "user", "second question")
        val model = LambdaChatModel { _, _ -> awaitCancellation() }
        val vm = viewModel(store = store, model = model)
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
        val store = ChatStore(app)
        val chat = store.newChat()
        store.saveMessage(chat, "user", "read the members page")
        store.saveMessage(chat, "assistant", "That page needs a login.")
        val model = ScriptedModel(ScriptedModel.Step.Answer("Checked it after login."))
        val vm = viewModel(store = store, model = model)
        vm.open(chat)

        vm.recheck("https://site.example/members")

        vm.await { it.answer == "Checked it after login." && !it.isRunning }
        val request = model.requests.single()
        assertTrue(request.messages.last().content.contains("https://site.example/members"))
        assertTrue(request.messages.any { it.content == "read the members page" })
        assertTrue(request.messages.any { it.content.contains("That page needs a login.") })
        assertEquals("Checked it after login.", vm.state.value.answer)
        assertEquals(4, store.messages(chat).size)
        assertEquals(chat, vm.state.value.chatId)
    }

    @Test
    fun `clearing history resets the live chat and stops an active run`() {
        val store = ChatStore(app)
        val chat = store.newChat()
        store.saveMessage(chat, "user", "old question")
        store.saveMessage(chat, "assistant", "old answer")
        val model = LambdaChatModel { _, _ -> awaitCancellation() }
        val vm = viewModel(store = store, model = model)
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
        val store = ChatStore(app)
        val chat = store.newChat()
        store.saveMessage(chat, "user", "old question")
        store.saveMessage(chat, "assistant", "old answer")
        val model = LambdaChatModel { _, _ -> awaitCancellation() }
        val vm = viewModel(store = store, model = model)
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
        var calls = 0
        val model = LambdaChatModel { request, _ ->
            when (calls++) {
                0 -> {
                    models += request.model
                    sendMessageResult("ok")
                }
                else -> ChatResult("", emptyList())
            }
        }
        val vm = viewModel(model = model, defaultModel = { "kimi-k3" })

        assertEquals("kimi-k3", vm.state.value.modelId)

        vm.send("fresh chat")
        vm.await { it.answer == "ok" && !it.isRunning }
        assertEquals(listOf("kimi-k3"), models)

        vm.setModel("glm-5.3")
        assertEquals("glm-5.3", vm.state.value.modelId)

        vm.newChat()
        assertEquals("kimi-k3", vm.state.value.modelId)
    }

    @Test
    fun `refreshFromStore refreshes the open matching chat only`() {
        val store = ChatStore(app)
        val chat = store.newChat()
        val other = store.newChat()
        val vm = viewModel(store = store, model = ScriptedModel())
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
        val store = ChatStore(app)
        store.clearAll()
        val vm = viewModel(store = store, model = ScriptedModel(ScriptedModel.Step.Answer("ok")))

        vm.open(9999L)
        assertNull(vm.state.value.chatId)

        val chat = store.newChat()
        vm.open(chat)
        store.clearAll()
        vm.send("after external clear")

        val state = vm.await { !it.isRunning && it.answer == "ok" }
        assertTrue(state.chatId != null && state.chatId != chat)
        val summaries = store.summaries()
        assertEquals(1, summaries.size)
        assertEquals(listOf("user", "assistant"), store.messages(summaries.single().id).map { it.role })
    }
}

package ai.strawberry.ui.chat

import ai.strawberry.agent.ActivityEvent
import ai.strawberry.agent.PageCache
import ai.strawberry.agent.ScriptedModel
import ai.strawberry.agent.Tool
import ai.strawberry.agent.ToolResult
import ai.strawberry.assist.AssistRequest
import ai.strawberry.browse.AssistGateway
import ai.strawberry.browse.ExtractedPage
import ai.strawberry.net.ChatModel
import ai.strawberry.net.ChatResult
import ai.strawberry.net.ModelCatalog
import ai.strawberry.net.ModelInfo
import ai.strawberry.net.StreamEvent
import ai.strawberry.store.AgentStore
import ai.strawberry.store.ChatStore
import ai.strawberry.store.StoredMessage
import ai.strawberry.ui.theme.StrawberryTheme
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import java.io.File
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ChatScreenTest {

    @get:Rule
    val compose = createComposeRule()

    private val app get() = RuntimeEnvironment.getApplication()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)

    @After
    fun tearDown() {
        scope.cancel()
        ModelCatalog.clear()
    }

    private fun viewModel(
        store: ChatStore = ChatStore(app),
        assist: FakeAssist = FakeAssist(),
        model: ChatModel = ScriptedModel(),
        toolFactory: (AssistGateway, PageCache) -> List<Tool> = { _, _ -> emptyList() },
    ): ChatViewModel = testTurnChainViewModel(
        store = store,
        agents = AgentStore(app),
        assist = assist,
        scope = scope,
        model = model,
        toolFactory = toolFactory,
    )

    private fun content(
        vm: ChatViewModel,
        onBack: () -> Unit = {},
        onNewChat: () -> Unit = {},
        onAssist: () -> Unit = {},
        onOpenUrl: (String) -> Unit = {},
        onOpenBrowser: () -> Unit = {},
    ) {
        compose.setContent {
            StrawberryTheme {
                ChatScreen(
                    vm,
                    onBack = onBack,
                    onNewChat = onNewChat,
                    onAssist = onAssist,
                    onOpenUrl = onOpenUrl,
                    onOpenBrowser = onOpenBrowser,
                )
            }
        }
    }

    @Test
    fun `interacting shows a feed row and the header opens the browser`() {
        val tool = TestTool("browse_probe") { _, ctx ->
            ctx.emit(ActivityEvent.Interacting("https://shop.example/reviews", "scroll_to_bottom"))
            awaitCancellation()
        }
        val vm = viewModel(
            model = ScriptedModel(ScriptedModel.Step.Tool("browse_probe", JSONObject(), id = "call_1")),
            toolFactory = { _, _ -> listOf(tool) },
        )
        vm.send("load the reviews")
        var opens = 0
        content(vm, onOpenBrowser = { opens++ })

        compose.onNodeWithContentDescription("Open browser").performClick()
        assertEquals(1, opens)

        compose.onNodeWithTag("run-status-pill").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Interacting").assertIsDisplayed()
        compose.onNodeWithContentDescription("shop.example").assertDoesNotExist()
    }

    @Test
    fun `tapping a visiting feed row opens the page in the browser`() {
        val tool = TestTool("browse_probe") { _, ctx ->
            ctx.emit(ActivityEvent.Visiting("https://a.example/reviews"))
            awaitCancellation()
        }
        val vm = viewModel(
            model = ScriptedModel(ScriptedModel.Step.Tool("browse_probe", JSONObject(), id = "call_1")),
            toolFactory = { _, _ -> listOf(tool) },
        )
        vm.send("check reviews")
        var opened: String? = null
        content(vm, onOpenUrl = { opened = it })

        compose.onNodeWithTag("run-status-pill").performClick()
        compose.waitForIdle()
        compose.onNodeWithContentDescription("Open page in browser").performClick()
        compose.waitForIdle()

        assertEquals("https://a.example/reviews", opened)
    }

    @Test
    fun `transcript renders user rows right aligned and answer as markdown`() {
        val store = ChatStore(app)
        val chat = store.newChat()
        store.saveMessage(chat, "user", "Compare mechanical keyboards")
        store.saveMessage(chat, "assistant", "# Best options\n\nI compared current prices.")
        store.saveMessage(chat, "tool", "hidden tool payload")
        val vm = viewModel(store)
        vm.open(chat)
        content(vm)

        compose.onNodeWithText("Compare mechanical keyboards").assertIsDisplayed()
        compose.onNodeWithText("Best options").assertIsDisplayed()
        compose.onNodeWithText("I compared current prices.").assertIsDisplayed()
        compose.onNodeWithText("hidden tool payload").assertDoesNotExist()

        val root = compose.onRoot().getUnclippedBoundsInRoot()
        val user = compose.onNodeWithText("Compare mechanical keyboards").getUnclippedBoundsInRoot()
        val answer = compose.onNodeWithText("I compared current prices.").getUnclippedBoundsInRoot()
        assertTrue("user row hugs the right edge", user.right.value > root.right.value * 0.55f)
        assertTrue("answer spans the full width", answer.left.value < root.right.value * 0.2f)
    }

    @Test
    @Config(qualifiers = "w400dp-h830dp")
    fun `running shows the model chosen status pill without old stage strip`() {
        val tool = TestTool("web_search") { _, _ -> awaitCancellation() }
        val vm = viewModel(
            model = ScriptedModel(
                ScriptedModel.Step.Tool(
                    "web_search",
                    JSONObject().put("query", "keyboards").put("status", "searching"),
                    id = "call_1",
                ),
            ),
            toolFactory = { _, _ -> listOf(tool) },
        )
        vm.send("find keyboards")
        content(vm)

        compose.onNodeWithTag("run-status-pill").assertIsDisplayed()
        compose.onNodeWithText("Searching").assertIsDisplayed()
        compose.onNodeWithTag("stage-strip").assertDoesNotExist()
        compose.onNodeWithTag("typing-indicator").assertDoesNotExist()
        compose.onNodeWithContentDescription("Stop").assertIsDisplayed()
    }

    @Test
    fun `feed renders a completed log with real search hits and no live header`() {
        val results = JSONArray().apply {
            repeat(5) { put(JSONObject().put("title", "hit $it")) }
        }
        val searchTool = TestTool("web_search") { _, ctx ->
            ctx.emit(ActivityEvent.Searching("best keyboards"))
            ToolResult(true, JSONObject().put("results", results))
        }
        val visitTool = TestTool("visit") { _, ctx ->
            ctx.emit(ActivityEvent.Visiting("https://a.example"))
            ctx.emit(ActivityEvent.Visiting("https://b.example"))
            ctx.emit(ActivityEvent.VisitFailed("https://bad.example", "HTTP 403"))
            ctx.cache.put(ExtractedPage("", "https://a.example", "A", "A", emptyList()))
            ctx.cache.put(ExtractedPage("", "https://b.example", "B", "B", emptyList()))
            ToolResult(true, JSONObject())
        }
        val vm = viewModel(
            model = ScriptedModel(
                ScriptedModel.Step.Tool("web_search", JSONObject().put("query", "best keyboards"), id = "call_1"),
                ScriptedModel.Step.Tool("visit", JSONObject().put("url", "https://a.example"), id = "call_2"),
                ScriptedModel.Step.Answer("Best options"),
            ),
            toolFactory = { _, _ -> listOf(searchTool, visitTool) },
        )
        vm.send("find keyboards")
        content(vm)

        compose.onNodeWithText("Thought").assertIsDisplayed()
        compose.onNodeWithText("Working").assertDoesNotExist()
        compose.onNodeWithTag("feed-timer").assertDoesNotExist()
        compose.onNodeWithText("Searched the web").assertDoesNotExist()

        compose.onNodeWithTag("run-status-pill").performClick()
        compose.waitForIdle()

        compose.onNodeWithTag("sheet-status").assertTextContains("Thought")
        compose.onNodeWithText("Searched the web").assertIsDisplayed()
        compose.onNodeWithText("5 hits").assertIsDisplayed()
        compose.onNodeWithText("2 hits").assertDoesNotExist()
        compose.onNodeWithText("Opened pages").assertIsDisplayed()
        compose.onNodeWithText("HTTP 403", substring = true).assertExists()
        compose.onNodeWithText("Finished").assertExists()
    }

    @Test
    fun `running feed shows a live timer`() {
        val tool = TestTool("browse_probe") { _, ctx ->
            ctx.emit(ActivityEvent.Searching("best keyboards"))
            awaitCancellation()
        }
        val vm = viewModel(
            model = ScriptedModel(ScriptedModel.Step.Tool("browse_probe", JSONObject(), id = "call_1")),
            toolFactory = { _, _ -> listOf(tool) },
        )
        vm.send("find keyboards")
        content(vm)

        compose.onNodeWithTag("run-status-pill").performClick()
        compose.waitForIdle()
        compose.onNodeWithTag("sheet-timer").assertIsDisplayed()
        compose.onNodeWithTag("sheet-status").assertTextContains("Thinking")
    }

    @Test
    fun `long conversations open at the newest message`() {
        val store = ChatStore(app)
        val chat = store.newChat()
        repeat(20) { index ->
            store.saveMessage(chat, "user", "question $index")
            store.saveMessage(chat, "assistant", "answer $index")
        }
        val vm = viewModel(store)
        vm.open(chat)
        content(vm)

        compose.onNodeWithText("answer 19").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "w400dp-h830dp")
    fun `sending follows the newest content when already at the bottom`() {
        val store = ChatStore(app)
        val chat = store.newChat()
        repeat(20) { index ->
            store.saveMessage(chat, "user", "question $index")
            store.saveMessage(chat, "assistant", "answer $index")
        }
        val tool = TestTool("browse_probe") { _, ctx ->
            ctx.emit(ActivityEvent.Searching("follow me"))
            awaitCancellation()
        }
        val vm = viewModel(
            store = store,
            model = ScriptedModel(ScriptedModel.Step.Tool("browse_probe", JSONObject(), id = "call_1")),
            toolFactory = { _, _ -> listOf(tool) },
        )
        vm.open(chat)
        content(vm)

        vm.send("new question")
        compose.waitForIdle()

        compose.onNodeWithText("new question").assertIsDisplayed()
    }

    @Test
    fun `tall stored answer opens at its newest line`() {
        val store = ChatStore(app)
        val chat = store.newChat()
        val lines = (1..40).joinToString("\n\n") { "Line $it" }
        store.saveMessage(chat, "user", "question")
        store.saveMessage(chat, "assistant", lines)
        val vm = viewModel(store)
        vm.open(chat)
        content(vm)

        compose.onNodeWithText("Line 40").assertIsDisplayed()
    }

    @Test
    fun `scrolling up inside a tall answer is not snapped back by live activity`() {
        val store = ChatStore(app)
        val chat = store.newChat()
        val lines = (1..40).joinToString("\n\n") { "Line $it" }
        store.saveMessage(chat, "user", "question")
        store.saveMessage(chat, "assistant", lines)
        val gate = CompletableDeferred<Unit>()
        val tool = TestTool("browse_probe") { _, ctx ->
            gate.await()
            ctx.emit(ActivityEvent.Searching("noise"))
            awaitCancellation()
        }
        val vm = viewModel(
            store = store,
            model = ScriptedModel(ScriptedModel.Step.Tool("browse_probe", JSONObject(), id = "call_1")),
            toolFactory = { _, _ -> listOf(tool) },
        )
        vm.open(chat)
        content(vm)
        vm.send("follow up")
        compose.waitForIdle()

        // Deliberately scroll up into the tall answer while live activity is waiting.
        compose.onNodeWithTag("chat-list").performTouchInput {
            swipeDown(startY = centerY - 120f, endY = centerY + 160f, durationMillis = 600)
        }
        compose.waitForIdle()

        val before = visibleAnswerLines()
        assertTrue("answer lines are on screen before the update", before.isNotEmpty())

        gate.complete(Unit)
        compose.waitForIdle()

        assertEquals("an update must not snap a scrolled-up reader", before, visibleAnswerLines())
    }

    private fun visibleAnswerLines(): Set<String> {
        val viewport = compose.onNodeWithTag("chat-list").fetchSemanticsNode().boundsInRoot
        return compose.onAllNodes(hasText("Line ", substring = true))
            .fetchSemanticsNodes()
            .filter { node ->
                val bounds = node.boundsInRoot
                bounds.top >= viewport.top && bounds.bottom <= viewport.bottom
            }
            .mapNotNull { node ->
                node.config.getOrNull(SemanticsProperties.Text)?.joinToString("") { it.text }
            }
            .filter { Regex("^Line \\d+$").matches(it) }
            .toSet()
    }

    @Test
    fun `running hides streamed text and shows finalizing pill`() {
        val model = LambdaChatModel { _, onEvent ->
            onEvent(StreamEvent.TextDelta("Draft answer"))
            awaitCancellation()
        }
        val vm = viewModel(model = model)
        vm.send("question")
        content(vm)

        compose.onNodeWithText("Draft answer").assertDoesNotExist()
        compose.onNodeWithTag("run-status-pill").assertIsDisplayed()
        compose.onNodeWithText("Finalizing").assertIsDisplayed()
        compose.onNodeWithTag("typing-indicator").assertDoesNotExist()
    }

    @Test
    fun `stuck card taps assist`() {
        val assist = FakeAssist()
        var opened = 0
        val tool = TestTool("browse_probe") { _, ctx ->
            ctx.emit(ActivityEvent.Stuck("https://cf.example"))
            awaitCancellation()
        }
        val vm = viewModel(
            assist = assist,
            model = ScriptedModel(ScriptedModel.Step.Tool("browse_probe", JSONObject(), id = "call_1")),
            toolFactory = { _, _ -> listOf(tool) },
        )
        vm.send("open the page")
        content(vm, onAssist = { opened++ })

        compose.onNodeWithTag("run-status-pill").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Tap to help").performClick()
        compose.waitForIdle()

        assertEquals(1, assist.tapped)
        assertEquals(1, opened)
    }

    @Test
    fun `resolved stuck row no longer taps assist`() {
        val url = "https://cf.example"
        val assist = FakeAssist()
        var openedAssist = 0
        val openedUrls = mutableListOf<String>()
        val tool = TestTool("browse_probe") { _, ctx ->
            ctx.emit(ActivityEvent.Stuck(url))
            ctx.emit(ActivityEvent.Resumed(url))
            ToolResult(true, JSONObject())
        }
        val vm = viewModel(
            assist = assist,
            model = ScriptedModel(
                ScriptedModel.Step.Tool("browse_probe", JSONObject(), id = "call_1"),
                ScriptedModel.Step.Answer("done"),
            ),
            toolFactory = { _, _ -> listOf(tool) },
        )
        vm.send("open the page")
        content(vm, onAssist = { openedAssist++ }, onOpenUrl = { openedUrls += it })

        compose.onNodeWithTag("run-status-pill").performClick()
        compose.waitForIdle()

        compose.onNodeWithText("Page needed you").assertIsDisplayed()
        compose.onNodeWithText("Tap to help").assertDoesNotExist()

        compose.onNodeWithText("Page needed you").performClick()
        compose.waitForIdle()

        assertEquals(0, assist.tapped)
        assertEquals(0, openedAssist)
        assertEquals(listOf(url), openedUrls)
    }

    @Test
    fun `composer send invokes the view model with the prompt`() {
        val model = ScriptedModel(ScriptedModel.Step.Answer("ok"))
        val vm = viewModel(model = model)
        content(vm)

        compose.onNodeWithContentDescription("Message").performTextInput("find good keyboards")
        compose.onNodeWithContentDescription("Send").performClick()
        compose.waitForIdle()

        assertEquals(
            listOf("find good keyboards"),
            model.requests.map { it.messages.last().content },
        )
    }

    @Test
    fun `stop shows the filled square and hides send`() {
        val model = LambdaChatModel { _, _ -> awaitCancellation() }
        val vm = viewModel(model = model)
        vm.send("go")
        content(vm)

        compose.onNodeWithContentDescription("Stop").assertIsDisplayed()
        compose.onNodeWithTag("stop-square", useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithContentDescription("Send").assertDoesNotExist()
    }

    @Test
    fun `long press opens the menu and delete only fires on confirm`() {
        val store = ChatStore(app)
        val chat = store.newChat()
        store.saveMessage(chat, "user", "Compare keyboards")
        store.saveMessage(chat, "assistant", "Best options")
        val vm = viewModel(store, model = ScriptedModel(ScriptedModel.Step.Answer("ok")))
        vm.open(chat)
        content(vm)

        compose.onNodeWithText("Compare keyboards").performTouchInput { longClick() }
        compose.onNodeWithText("Edit").assertIsDisplayed()
        compose.onNodeWithText("Copy").assertIsDisplayed()
        compose.onNodeWithText("Share").assertIsDisplayed()

        val actions = compose.onNodeWithContentDescription("Message actions").getUnclippedBoundsInRoot()
        assertTrue("actions target is 48dp wide", actions.right.value - actions.left.value >= 48f)
        assertTrue("actions target is 48dp tall", actions.bottom.value - actions.top.value >= 48f)

        compose.onNodeWithText("Delete").performClick()
        compose.onNodeWithText("Delete message?").assertIsDisplayed()
        assertEquals("nothing deleted before confirmation", 2, store.messages(chat).size)

        compose.onNodeWithText("Cancel").performClick()
        assertEquals(2, store.messages(chat).size)

        compose.onNodeWithContentDescription("Message actions").performClick()
        compose.onNodeWithText("Delete").performClick()
        compose.onNodeWithText("Delete message?").assertIsDisplayed()
        compose.onNodeWithText("Delete").performClick()

        assertEquals(1, store.messages(chat).size)
        assertEquals("Best options", store.messages(chat).single().content)

        // Edit purges the thread from the edited message onward; the composer holds the old text.
        vm.send("Edit me")
        compose.onNodeWithText("Edit me").performTouchInput { longClick() }
        compose.onNodeWithText("Edit").performClick()

        assertEquals("edit purges the edited row and everything after it", 1, store.messages(chat).size)
        assertEquals("Best options", store.messages(chat).single().content)
        assertEquals(1, vm.state.value.transcript.size)
    }

    @Test
    fun `new chat clears an unsent composer draft`() {
        val vm = viewModel(model = ScriptedModel(ScriptedModel.Step.Answer("ok")))
        content(vm, onNewChat = { vm.newChat() })

        compose.onNodeWithContentDescription("Message").performTextInput("unsent draft")
        compose.onNodeWithContentDescription("Message").assertTextContains("unsent draft")

        compose.onNodeWithContentDescription("New chat").performClick()
        compose.waitForIdle()

        val editable = compose.onNodeWithContentDescription("Message")
            .fetchSemanticsNode().config[SemanticsProperties.EditableText].text
        assertEquals("", editable)
    }

    @Test
    fun `header buttons invoke callbacks`() {
        var backs = 0
        var newChats = 0
        val vm = viewModel()
        content(vm, onBack = { backs++ }, onNewChat = { newChats++ })

        compose.onNodeWithContentDescription("Back").performClick()
        compose.onNodeWithContentDescription("New chat").performClick()

        assertEquals(1, backs)
        assertEquals(1, newChats)
    }

    @Test
    fun `vision warning covers stored images but respects vision models`() {
        ModelCatalog.update(
            listOf(
                ModelInfo("deepseek-v4-flash", "DeepSeek V4 Flash", 1_000_000, false),
                ModelInfo("gpt-5.6-luna", "GPT-5.6 Luna", 1_050_000, true),
            ),
        )
        val stored = listOf(StoredMessage("user", "photo", "/tmp/a.jpg", "image/jpeg"))
        val textOnly = listOf(StoredMessage("user", "text"))

        assertFalse(needsVisionWarning(null, textOnly, "deepseek-v4-flash"))
        assertTrue(needsVisionWarning(null, stored, "deepseek-v4-flash"))
        assertFalse(needsVisionWarning(null, stored, "gpt-5.6-luna"))
        assertTrue(
            needsVisionWarning(
                StoredAttachment("/tmp/b.jpg", "image/jpeg"),
                textOnly,
                "deepseek-v4-flash",
            ),
        )
        assertTrue(
            needsVisionWarning(
                null,
                stored,
                listOf("gpt-5.6-luna", "deepseek-v4-flash"),
            ),
        )
        assertFalse(needsVisionWarning(null, stored, listOf("gpt-5.6-luna")))
    }

    @Test
    fun `history images trigger the vision warning before a text-only send`() {
        val store = ChatStore(app)
        val chat = store.newChat()
        val image = File(app.filesDir, "history-${System.nanoTime()}.jpg")
        image.writeBytes(byteArrayOf(1, 2, 3))
        store.saveMessage(chat, "user", "earlier photo", image.absolutePath, "image/jpeg")
        val model = ScriptedModel(ScriptedModel.Step.Answer("ok"))
        val vm = viewModel(store = store, model = model)
        vm.open(chat)
        vm.setModel("deepseek-v4-flash")
        content(vm)

        compose.onNodeWithContentDescription("Message").performTextInput("what is this?")
        compose.onNodeWithContentDescription("Send").performClick()

        compose.onNodeWithText("Send anyway?", substring = true).assertIsDisplayed()
        assertTrue("nothing sent before the heads-up", model.requests.isEmpty())

        compose.onNodeWithText("Send").performClick()
        compose.waitForIdle()
        assertEquals(
            listOf("what is this?"),
            model.requests.map { it.messages.last().content },
        )
    }

    @Test
    fun `pending assist banner survives a chat switch and opens assist`() {
        val store = ChatStore(app)
        val stuckChat = store.newChat()
        store.saveMessage(stuckChat, "user", "stuck page")
        val assist = FakeAssist()
        var opened = 0
        val vm = viewModel(store = store, assist = assist)
        vm.open(stuckChat)
        assist.push(AssistRequest("https://cf.example"))
        vm.open(store.newChat())
        content(vm, onAssist = { opened++ })

        compose.onNodeWithTag("assist-banner").assertIsDisplayed()
        compose.onNodeWithTag("assist-banner").performClick()

        assertEquals(1, opened)
        assertEquals(1, assist.tapped)
    }

    @Test
    fun `long drafts scroll inside the composer and keep Send visible`() {
        val vm = viewModel()
        content(vm)

        compose.onNodeWithContentDescription("Message")
            .performTextInput((1..120).joinToString("\n") { "line $it" })

        compose.onNodeWithContentDescription("Send").assertIsDisplayed()
    }

    private class FakeAssist : AssistSession {
        private val _pending = MutableStateFlow<AssistRequest?>(null)
        override val pending: StateFlow<AssistRequest?> = _pending
        var tapped = 0

        fun push(request: AssistRequest?) {
            _pending.value = request
        }

        override suspend fun request(url: String): Boolean = false

        override fun onAssistTapped() {
            tapped++
        }

        override fun continueAfterHuman() = Unit

        override fun cancel() = Unit
    }
}

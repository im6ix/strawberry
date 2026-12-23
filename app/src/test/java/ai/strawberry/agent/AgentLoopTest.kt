package ai.strawberry.agent

import ai.strawberry.browse.ExtractedPage
import ai.strawberry.net.ChatMessage
import ai.strawberry.net.ChatModel
import ai.strawberry.net.ChatRequest
import ai.strawberry.net.ChatResult
import ai.strawberry.net.GoApiClient
import ai.strawberry.net.ModelCatalog
import ai.strawberry.net.ModelInfo
import ai.strawberry.net.PendingToolCall
import ai.strawberry.net.StreamEvent
import java.time.ZonedDateTime
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.coroutines.Continuation
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.startCoroutine
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AgentLoopTest {

    private class FakeClient(
        private val script: (Int, ChatRequest) -> ChatResult,
    ) : GoApiClient("https://fake.invalid/v1/chat/completions", "test-key") {
        val requests = mutableListOf<ChatRequest>()

        override suspend fun streamChat(req: ChatRequest, onEvent: (StreamEvent) -> Unit): ChatResult {
            val result = script(requests.size, req)
            requests += req
            result.content.takeIf { it.isNotEmpty() }?.let { onEvent(StreamEvent.TextDelta(it)) }
            return result
        }
    }

    private class FakeTool(
        override val name: String,
        private val block: suspend (JSONObject, RunContext) -> ToolResult,
    ) : Tool {
        val received = mutableListOf<JSONObject>()

        override fun schema(): JSONObject = JSONObject()
            .put("type", "function")
            .put("function", JSONObject().put("name", name))

        override suspend fun execute(args: JSONObject, ctx: RunContext): ToolResult {
            received += args
            return block(args, ctx)
        }
    }

    private fun call(id: String, name: String, args: String = "{}") =
        PendingToolCall(0, id, name, args)

    private val fixedNow = ZonedDateTime.parse("2026-12-23T09:30:00+01:00[Europe/Berlin]")
    private val prompt = SystemPrompt.text(fixedNow)

    private fun runLoop(
        client: ChatModel,
        registry: ToolRegistry = ToolRegistry(emptyList()),
        turn: ChatMessage = ChatMessage("user", "find reviews"),
        history: List<ChatMessage> = emptyList(),
        events: MutableList<LoopEvent> = mutableListOf(),
        maxToolCalls: Int = 20,
        cache: PageCache = PageCache(),
    ): String = runSuspending {
        AgentLoop(client, registry, maxToolCalls, cache, systemPrompt = prompt)
            .run("test-model", turn, history) { events += it }
    }

    private fun fixture(name: String): String =
        checkNotNull(javaClass.classLoader!!.getResource("stream/$name")) { "missing fixture $name" }.readText()

    private fun imageUrl(content: JSONArray, index: Int): String =
        content.getJSONObject(index).getJSONObject("image_url").getString("url")

    @Test
    fun `dispatches tool call and loops with result`() {
        val tool = FakeTool("visit") { _, ctx ->
            ctx.cache.put(ExtractedPage("", "https://example.com", "Example", "page text", emptyList()))
            ctx.emit(ActivityEvent.Visiting("https://example.com"))
            ToolResult(true, JSONObject().put("page_id", "p1"))
        }
        val client = FakeClient { n, _ ->
            if (n == 0) {
                ChatResult("Let me look.", listOf(call("call_1", "visit", """{"url":"https://example.com"}""")))
            } else {
                ChatResult("Final answer.", emptyList())
            }
        }
        val events = mutableListOf<LoopEvent>()

        val answer = runLoop(client, ToolRegistry(listOf(tool)), events = events)

        assertEquals("Final answer.", answer)
        assertEquals("https://example.com", tool.received.single().getString("url"))
        assertEquals(2, client.requests.size)

        val sent = client.requests[1].messages
        assertEquals(ChatMessage("system", prompt), sent[0])
        assertEquals(ChatMessage("user", "find reviews"), sent[1])
        assertEquals("assistant", sent[2].role)
        assertEquals("Let me look.", sent[2].content)
        assertEquals(listOf(call("call_1", "visit", """{"url":"https://example.com"}""")), sent[2].toolCalls)
        assertEquals("tool", sent[3].role)
        assertEquals("call_1", sent[3].toolCallId)
        assertEquals("p1", JSONObject(sent[3].content).getString("page_id"))

        val tools = client.requests[0].tools
        assertEquals(1, tools.length())
        assertEquals("visit", tools.getJSONObject(0).getJSONObject("function").getString("name"))

        assertEquals(1, events.filterIsInstance<ActivityEvent.Visiting>().size)
        assertEquals(2, events.filterIsInstance<LoopEvent.AnswerDelta>().size)
        assertEquals("Final answer.", events.filterIsInstance<LoopEvent.AnswerDelta>().last().text)
        assertEquals(1, events.filterIsInstance<LoopEvent.Done>().size)
        assertEquals(1, events.filterIsInstance<LoopEvent.Done>().single().visitedPages)
    }

    @Test
    fun `injected page cache reaches run context`() {
        val cache = PageCache()
        var seen: PageCache? = null
        val tool = FakeTool("visit") { _, ctx ->
            seen = ctx.cache
            ToolResult(true, JSONObject())
        }
        val client = FakeClient { n, _ ->
            if (n == 0) {
                ChatResult("", listOf(call("call_1", "visit")))
            } else {
                ChatResult("done", emptyList())
            }
        }

        runLoop(client, ToolRegistry(listOf(tool)), cache = cache)

        assertSame(cache, seen)
    }

    @Test
    fun `enforces step cap`() {
        val tool = FakeTool("visit") { _, _ -> ToolResult(true, JSONObject()) }
        val client = FakeClient { n, _ -> ChatResult("", listOf(call("call_$n", "visit"))) }
        val events = mutableListOf<LoopEvent>()

        val answer = runLoop(client, ToolRegistry(listOf(tool)), events = events)

        assertEquals(20, tool.received.size)
        assertEquals(20, client.requests.size)
        assertEquals(1, events.count { it is LoopEvent.WrapUpNotice })
        val wrapUpAt = events.indexOfFirst { it is LoopEvent.WrapUpNotice }
        assertEquals(19, events.take(wrapUpAt).count { it is LoopEvent.ToolFinished })
        assertTrue(answer.isNotBlank())
        assertTrue(client.requests[19].messages.any { it.content == SystemPrompt.wrapUpNotice })
        assertEquals(1, events.filterIsInstance<LoopEvent.Done>().size)
    }

    @Test
    fun `tool exception becomes error result`() {
        val tool = FakeTool("visit") { _, _ -> throw IllegalStateException("boom") }
        val client = FakeClient { n, _ ->
            if (n == 0) ChatResult("", listOf(call("call_1", "visit"))) else ChatResult("recovered", emptyList())
        }
        val events = mutableListOf<LoopEvent>()

        val answer = runLoop(client, ToolRegistry(listOf(tool)), events = events)

        assertEquals("recovered", answer)
        assertEquals(2, client.requests.size)
        val error = JSONObject(client.requests[1].messages.last().content).getString("error")
        assertTrue(error.contains("boom"))
        assertFalse(events.filterIsInstance<LoopEvent.ToolFinished>().single().result.ok)
    }

    @Test
    fun `unknown tool name yields error result`() {
        val client = FakeClient { n, _ ->
            if (n == 0) ChatResult("", listOf(call("call_1", "browse"))) else ChatResult("done", emptyList())
        }
        val events = mutableListOf<LoopEvent>()

        val answer = runLoop(client, events = events)

        assertEquals("done", answer)
        assertEquals(2, client.requests.size)
        val message = client.requests[1].messages.last()
        assertEquals("tool", message.role)
        assertEquals("call_1", message.toolCallId)
        assertTrue(JSONObject(message.content).getString("error").contains("browse"))
        assertFalse(events.filterIsInstance<LoopEvent.ToolFinished>().single().result.ok)
    }

    @Test
    fun `bad json args yield error result`() {
        val tool = FakeTool("visit") { _, _ -> ToolResult(true, JSONObject()) }
        val client = FakeClient { n, _ ->
            if (n == 0) {
                ChatResult("", listOf(call("call_1", "visit", "{not json")))
            } else {
                ChatResult("done", emptyList())
            }
        }
        val events = mutableListOf<LoopEvent>()

        val answer = runLoop(client, ToolRegistry(listOf(tool)), events = events)

        assertEquals("done", answer)
        assertTrue(tool.received.isEmpty())
        val error = JSONObject(client.requests[1].messages.last().content).getString("error")
        assertTrue(error.contains("arguments"))
        assertFalse(events.filterIsInstance<LoopEvent.ToolFinished>().single().result.ok)
    }

    @Test
    fun `empty result terminates with empty answer`() {
        val client = FakeClient { _, _ -> ChatResult("", emptyList()) }
        val events = mutableListOf<LoopEvent>()

        val answer = runLoop(client, events = events)

        assertEquals("", answer)
        assertEquals(1, client.requests.size)
        assertEquals(0, events.filterIsInstance<LoopEvent.Done>().single().visitedPages)
    }

    @Test
    fun `history sits between system prompt and new turn in order`() {
        val client = FakeClient { _, _ -> ChatResult("ok", emptyList()) }

        runLoop(
            client,
            history = listOf(ChatMessage("user", "earlier"), ChatMessage("assistant", "answer")),
            turn = ChatMessage("user", "follow-up"),
        )

        assertEquals(
            listOf(
                ChatMessage("system", prompt),
                ChatMessage("user", "earlier"),
                ChatMessage("assistant", "answer"),
                ChatMessage("user", "follow-up"),
            ),
            client.requests.single().messages,
        )
    }

    @Test
    fun `no history keeps system and turn only`() {
        val client = FakeClient { _, _ -> ChatResult("ok", emptyList()) }

        runLoop(client, turn = ChatMessage("user", "find reviews"))

        assertEquals(
            listOf(ChatMessage("system", prompt), ChatMessage("user", "find reviews")),
            client.requests.single().messages,
        )
    }

    @Test
    fun `turn images encode as multimodal parts`() {
        val server = MockWebServer()
        server.start()
        try {
            server.enqueue(
                MockResponse()
                    .setHeader("Content-Type", "text/event-stream")
                    .setBody(fixture("text.sse")),
            )
            val client = GoApiClient(server.url("/v1/chat/completions").toString(), "test-key")

            runLoop(client, turn = ChatMessage("user", "look at this", images = listOf("AAAA", "BBBB")))

            val content = JSONObject(server.takeRequest().body.readUtf8())
                .getJSONArray("messages").getJSONObject(1).getJSONArray("content")
            assertEquals(3, content.length())
            assertEquals("text", content.getJSONObject(0).getString("type"))
            assertEquals("look at this", content.getJSONObject(0).getString("text"))
            assertEquals("data:image/jpeg;base64,AAAA", imageUrl(content, 1))
            assertEquals("data:image/jpeg;base64,BBBB", imageUrl(content, 2))
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `history images encode as multimodal parts`() {
        val server = MockWebServer()
        server.start()
        try {
            server.enqueue(
                MockResponse()
                    .setHeader("Content-Type", "text/event-stream")
                    .setBody(fixture("text.sse")),
            )
            val client = GoApiClient(server.url("/v1/chat/completions").toString(), "test-key")

            runLoop(
                client,
                turn = ChatMessage("user", "and this?"),
                history = listOf(
                    ChatMessage("user", "earlier", images = listOf("CCCC")),
                    ChatMessage("assistant", "answer"),
                ),
            )

            val messages = JSONObject(server.takeRequest().body.readUtf8()).getJSONArray("messages")
            val historyContent = messages.getJSONObject(1).getJSONArray("content")
            assertEquals(2, historyContent.length())
            assertEquals("text", historyContent.getJSONObject(0).getString("type"))
            assertEquals("earlier", historyContent.getJSONObject(0).getString("text"))
            assertEquals("data:image/jpeg;base64,CCCC", imageUrl(historyContent, 1))
            assertEquals("and this?", messages.getJSONObject(3).getString("content"))
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `scripted model drives a real tool and sees tool result in second request`() {
        val tool = FakeTool("visit") { args, _ ->
            ToolResult(true, JSONObject().put("ok", true).put("url", args.getString("url")))
        }
        val model = ScriptedModel(
            ScriptedModel.Step.Tool("visit", JSONObject().put("url", "https://example.com")),
            ScriptedModel.Step.Answer("done"),
        )
        val events = mutableListOf<LoopEvent>()

        val answer = runLoop(model, ToolRegistry(listOf(tool)), events = events)

        assertEquals("done", answer)
        assertEquals(2, model.requests.size)
        val toolMessage = model.requests[1].messages.last()
        assertEquals("tool", toolMessage.role)
        assertEquals("call_1", toolMessage.toolCallId)
        assertEquals("https://example.com", JSONObject(toolMessage.content).getString("url"))
        assertTrue(events.any { it is LoopEvent.ToolFinished && it.result.ok })
    }

    @Test
    fun `tool results are capped and oldest results clip before overflowing a small model window`() {
        ModelCatalog.update(listOf(ModelInfo("budget-model", "Budget", 1_000, vision = false)))
        try {
            val huge = ToolResult(
                true,
                JSONObject().put("text", "x".repeat(5_000)),
            )
            val tool = FakeTool("visit") { _, _ -> huge }
            val client = FakeClient { n, _ ->
                if (n == 0) {
                    ChatResult(
                        "",
                        listOf(
                            call("call_1", "visit"),
                            call("call_2", "visit"),
                            call("call_3", "visit"),
                            call("call_4", "visit"),
                        ),
                    )
                } else {
                    ChatResult("done", emptyList())
                }
            }

            val answer = runSuspending {
                AgentLoop(
                    client,
                    ToolRegistry(listOf(tool)),
                    maxToolCalls = 20,
                    cache = PageCache(),
                    systemPrompt = "system prompt",
                ).run(
                    "budget-model",
                    ChatMessage("user", "go"),
                    emptyList(),
                ) { }
            }

            assertEquals("done", answer)
            val second = client.requests[1]
            val toolMessages = second.messages.filter { it.role == "tool" }
            assertEquals(4, toolMessages.size)
            assertTrue(toolMessages.all { it.content.length < 2_000 })
            assertTrue(toolMessages.all { it.content.contains("[truncated]") })
            assertTrue(toolMessages[0].content.length < toolMessages.last().content.length)
            val usable = ContextBudget.usableWindow(1_000)
            val total = ContextBudget.estimateMessagesTokens(second.messages) +
                ContextBudget.estimateToolSchemasTokens(second.tools)
            assertTrue(total <= usable)
        } finally {
            ModelCatalog.clear()
        }
    }

    @Test
    fun `oversized system prompt and current turn are clipped before the request`() {
        ModelCatalog.update(listOf(ModelInfo("budget-model", "Budget", 1_000, vision = false)))
        try {
            val client = FakeClient { _, _ -> ChatResult("ok", emptyList()) }
            runSuspending {
                AgentLoop(
                    client,
                    ToolRegistry(emptyList()),
                    systemPrompt = "system ".repeat(4_000),
                ).run(
                    "budget-model",
                    ChatMessage("user", "question ".repeat(4_000)),
                    emptyList(),
                ) { }
            }

            val request = client.requests.single()
            val total = ContextBudget.estimateMessagesTokens(request.messages) +
                ContextBudget.estimateToolSchemasTokens(request.tools)
            assertTrue(total <= ContextBudget.usableWindow(1_000))
            assertTrue(request.messages.first().content.contains("[truncated]"))
            assertTrue(request.messages.last().content.contains("[truncated]"))
        } finally {
            ModelCatalog.clear()
        }
    }

    @Test
    fun `oversized current turn preserves a normal system prompt`() {
        ModelCatalog.update(listOf(ModelInfo("budget-model", "Budget", 1_000, vision = false)))
        try {
            val client = FakeClient { _, _ -> ChatResult("ok", emptyList()) }
            runSuspending {
                AgentLoop(
                    client,
                    ToolRegistry(emptyList()),
                    systemPrompt = "keep me",
                ).run(
                    "budget-model",
                    ChatMessage("user", "question ".repeat(4_000)),
                    emptyList(),
                ) { }
            }

            val request = client.requests.single()
            val total = ContextBudget.estimateMessagesTokens(request.messages) +
                ContextBudget.estimateToolSchemasTokens(request.tools)
            assertTrue(total <= ContextBudget.usableWindow(1_000))
            assertEquals("keep me", request.messages.first().content)
            assertTrue(request.messages.last().content.contains("[truncated]"))
        } finally {
            ModelCatalog.clear()
        }
    }

    @Test
    fun `long tool loop stays within budget by clipping and dropping old exchanges`() {
        ModelCatalog.update(listOf(ModelInfo("budget-model", "Budget", 1_000, vision = false)))
        try {
            val tool = FakeTool("visit") { _, _ ->
                ToolResult(true, JSONObject().put("text", "x".repeat(5_000)))
            }
            val client = FakeClient { n, _ ->
                if (n < 12) {
                    ChatResult("", listOf(call("call_$n", "visit")))
                } else {
                    ChatResult("done", emptyList())
                }
            }
            val answer = runSuspending {
                AgentLoop(
                    client,
                    ToolRegistry(listOf(tool)),
                    maxToolCalls = 20,
                    cache = PageCache(),
                    systemPrompt = "system prompt",
                ).run(
                    "budget-model",
                    ChatMessage("user", "go"),
                    emptyList(),
                ) { }
            }

            assertEquals("done", answer)
            assertTrue(client.requests.size > 5)
            val usable = ContextBudget.usableWindow(1_000)
            for (request in client.requests) {
                val total = ContextBudget.estimateMessagesTokens(request.messages) +
                    ContextBudget.estimateToolSchemasTokens(request.tools)
                assertTrue("request ${client.requests.indexOf(request)} over budget: $total > $usable", total <= usable)
            }
        } finally {
            ModelCatalog.clear()
        }
    }

    @Test
    fun `oversized tool call arguments are counted and clipped in later requests`() {
        ModelCatalog.update(listOf(ModelInfo("budget-model", "Budget", 1_000, vision = false)))
        try {
            val hugeArgs = JSONObject().put("text", "x".repeat(10_000)).toString()
            val tool = FakeTool("visit") { _, _ -> ToolResult(true, JSONObject().put("ok", true)) }
            val client = FakeClient { n, _ ->
                if (n == 0) {
                    ChatResult("", listOf(call("call_1", "visit", hugeArgs)))
                } else {
                    ChatResult("done", emptyList())
                }
            }
            val answer = runSuspending {
                AgentLoop(
                    client,
                    ToolRegistry(listOf(tool)),
                    cache = PageCache(),
                    systemPrompt = "system prompt",
                ).run(
                    "budget-model",
                    ChatMessage("user", "go"),
                    emptyList(),
                ) { }
            }

            assertEquals("done", answer)
            assertEquals(2, client.requests.size)
            val second = client.requests[1]
            val total = ContextBudget.estimateMessagesTokens(second.messages) +
                ContextBudget.estimateToolSchemasTokens(second.tools)
            assertTrue(total <= ContextBudget.usableWindow(1_000))
            val assistant = second.messages.first { it.role == "assistant" }
            val recordedArgs = assistant.toolCalls.single().args
            assertTrue(recordedArgs.length < hugeArgs.length)
            assertTrue(recordedArgs.contains("[truncated]"))
        } finally {
            ModelCatalog.clear()
        }
    }

    @Test
    fun `cancellation during tool execution terminates the loop`() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val tool = FakeTool("visit") { _, _ ->
            started.complete(Unit)
            awaitCancellation()
        }
        val client = FakeClient { _, _ ->
            ChatResult("", listOf(call("call_1", "visit")))
        }
        val events = mutableListOf<LoopEvent>()

        val job = launch {
            AgentLoop(client, ToolRegistry(listOf(tool))).run("test-model", ChatMessage("user", "find reviews"), emptyList()) { events += it }
        }
        started.await()
        job.cancel()
        withTimeout(2_000) { job.join() }

        assertTrue(job.isCancelled)
        assertFalse(events.any { it is LoopEvent.Done })
    }

    private fun <T> runSuspending(block: suspend () -> T): T {
        var outcome: Result<T>? = null
        val done = CountDownLatch(1)
        block.startCoroutine(
            Continuation(EmptyCoroutineContext) { result ->
                outcome = result
                done.countDown()
            },
        )
        assertTrue("AgentLoop.run did not finish", done.await(10, TimeUnit.SECONDS))
        return outcome!!.getOrThrow()
    }
}

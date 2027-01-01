package ai.strawberry

import ai.strawberry.agent.TurnChainRunner
import ai.strawberry.assist.AssistRequest
import ai.strawberry.browse.ChallengeDetector
import ai.strawberry.browse.FastFetchResult
import ai.strawberry.browse.FastFetcher
import ai.strawberry.browse.FetchEngine
import ai.strawberry.browse.BrowserResult
import ai.strawberry.browse.WebViewEngine
import ai.strawberry.browse.WebViewResult
import ai.strawberry.net.GoApiClient
import ai.strawberry.store.AgentStore
import ai.strawberry.store.ChatStore
import ai.strawberry.store.StoredMessage
import ai.strawberry.tools.VisitTool
import ai.strawberry.ui.chat.AssistSession
import ai.strawberry.ui.chat.ChatViewModel
import ai.strawberry.ui.chat.FeedItem
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** The real send stack: ChatViewModel -> TurnChainRunner -> AgentLoop -> GoApiClient SSE -> VisitTool -> ChatStore. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class FullRunTest {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    private val server = MockWebServer()

    @After
    fun tearDown() {
        scope.cancel()
        runCatching { server.shutdown() }
    }

    private fun fixture(name: String): String =
        checkNotNull(javaClass.classLoader!!.getResource("stream/$name")).readText()

    private val unusedWeb = object : WebViewEngine {
        override suspend fun load(url: String, visible: Boolean): WebViewResult = error("unexpected webview load")
        override suspend fun browserAction(
            url: String,
            action: String,
            ref: String?,
            text: String?,
            option: String?,
            visible: Boolean,
        ): BrowserResult = error("unexpected webview browserAction")
    }

    private class NoAssist : AssistSession {
        override val pending: StateFlow<AssistRequest?> = MutableStateFlow(null)
        override suspend fun request(url: String): Boolean = false
        override fun onAssistTapped() = Unit
        override fun continueAfterHuman() = Unit
        override fun cancel() = Unit
    }

    @Test
    fun `real model stream drives a visit tool and persists the answer`() {
        server.start()
        server.enqueue(
            MockResponse()
                .setHeader("Content-Type", "text/event-stream")
                .setBody(fixture("toolcall.sse")),
        )
        server.enqueue(
            MockResponse()
                .setHeader("Content-Type", "text/event-stream")
                .setBody(fixture("sendmessage.sse")),
        )
        server.enqueue(
            MockResponse()
                .setHeader("Content-Type", "text/event-stream")
                .setBody("data: [DONE]\n\n"),
        )

        val html = """
            <html><head><title>Strawberry season</title></head>
            <body><p>Ripe berries arrive in June.</p></body></html>
        """.trimIndent()
        val fast = FastFetcher(
            OkHttpClient.Builder().addInterceptor { chain ->
                val result = FastFetchResult.Html(html, 200)
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(result.status)
                    .message("fake")
                    .body(result.html.toResponseBody("text/html".toMediaType()))
                    .build()
            }.build(),
        )
        val app = RuntimeEnvironment.getApplication()
        app.deleteDatabase("strawberry.db")
        val store = ChatStore(app)
        val agents = AgentStore(app)
        val client = GoApiClient(server.url("/v1/chat/completions").toString(), "sk-test", "sess-full")
        val vm = ChatViewModel(
            store = store,
            assist = NoAssist(),
            scope = scope,
            defaultModel = { "test-model" },
            agents = agents,
            newTurnChain = { gateway ->
                TurnChainRunner(
                    store = store,
                    agents = agents,
                    client = client,
                    defaultModel = { "test-model" },
                    toolFactory = { _, _, cache ->
                        val fetch = FetchEngine(fast, unusedWeb, ChallengeDetector(), cache, gateway)
                        listOf(VisitTool(fetch))
                    },
                )
            },
        )

        vm.send("find strawberry season")
        val state = runBlocking { withTimeout(10_000) { vm.state.first { !it.isRunning } } }

        assertEquals("Hello world", state.answer)
        assertFalse(state.isRunning)
        assertTrue(state.feed.any { it is FeedItem.ToolFinished && it.name == "visit" && it.ok })
        assertTrue(state.feed.any { it is FeedItem.Done && it.visitedPages == 1 })
        val chat = store.summaries().single()
        assertEquals(
            listOf(
                StoredMessage("user", "find strawberry season"),
                StoredMessage("assistant", "Hello world", senderAgentId = store.strawberryAgentId()),
            ),
            store.messages(chat.id),
        )
        assertEquals("Hello world", chat.preview)

        val first = server.takeRequest()
        val firstBody = JSONObject(first.body.readUtf8())
        assertEquals("sess-full", first.getHeader("x-opencode-session"))
        assertEquals("find strawberry season", firstBody.getJSONArray("messages").getJSONObject(1).getString("content"))
        assertEquals("send_message", firstBody.getJSONArray("tools").getJSONObject(0).getJSONObject("function").getString("name"))
        val toolNames = (0 until firstBody.getJSONArray("tools").length()).map { index ->
            firstBody.getJSONArray("tools").getJSONObject(index).getJSONObject("function").getString("name")
        }
        assertTrue("visit" in toolNames)

        val second = server.takeRequest()
        val secondMessages = JSONObject(second.body.readUtf8()).getJSONArray("messages")
        val assistant = secondMessages.getJSONObject(2)
        assertEquals("visit", assistant.getJSONArray("tool_calls").getJSONObject(0).getJSONObject("function").getString("name"))
        val tool = secondMessages.getJSONObject(3)
        assertEquals("tool", tool.getString("role"))
        assertEquals("call_1", tool.getString("tool_call_id"))
        val payload = JSONObject(tool.getString("content"))
        assertEquals("Strawberry season", payload.getString("title"))
        assertTrue(payload.getString("text").contains("Ripe berries"))
        assertTrue(payload.has("page_id"))
    }
}

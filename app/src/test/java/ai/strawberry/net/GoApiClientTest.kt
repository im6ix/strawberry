package ai.strawberry.net

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.io.IOException
import kotlin.coroutines.Continuation
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.startCoroutine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class GoApiClientTest {

    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun client(sessionId: String = "sess-default") =
        GoApiClient(server.url("/v1/chat/completions").toString(), "sk-go-test", sessionId)

    private fun request() =
        ChatRequest("deepseek-v4-flash", listOf(ChatMessage("user", "what is strawberry?")), JSONArray())

    @Test
    fun `listModels reads metadata from the models endpoint and authenticates`() = runBlocking {
        server.enqueue(
            MockResponse().setBody(
                """{"data":[
                    {"id":"one","name":"One Chat","type":"chat","capabilities":{"tools":{"supported":true}},"modalities":{"input":["text","image/png"]},"limit":{"context":200000}},
                    {"id":"two","name":"Two Chat","type":"chat","capabilities":{"tools":{"supported":true}},"modalities":{"input":["text"]},"limit":{"context":64000}},
                    {"id":"embed","type":"embedding","capabilities":{"tools":{"supported":false}}}
                ]}""",
            ),
        )

        val models = client().listModels()

        assertEquals(listOf("one", "two"), models.map { it.id })
        assertEquals("One Chat", models[0].display)
        assertEquals(200_000, models[0].context)
        assertTrue(models[0].vision)
        assertEquals("Two Chat", models[1].display)
        assertEquals(64_000, models[1].context)
        assertTrue(!models[1].vision)
        val sent = server.takeRequest()
        assertEquals("/v1/models", sent.path)
        assertEquals("Bearer sk-go-test", sent.getHeader("Authorization"))
        assertEquals("sess-default", sent.getHeader("x-opencode-session"))
    }

    @Test
    fun `parse reads metadata and keeps only tool-capable chat models`() {
        val data = JSONArray()
            .put(
                JSONObject()
                    .put("id", "one")
                    .put("name", "One Model")
                    .put("type", "chat")
                    .put("capabilities", JSONObject().put("tools", JSONObject().put("supported", true)))
                    .put("modalities", JSONObject().put("input", JSONArray().put("text").put("image/png")))
                    .put("limit", JSONObject().put("context", 250_000)),
            )
            .put(
                JSONObject()
                    .put("id", "embed")
                    .put("type", "embedding")
                    .put("capabilities", JSONObject().put("tools", JSONObject().put("supported", false))),
            )
            .put(JSONObject().put("id", "plain"))

        val models = ModelCatalog.parse(data)

        assertEquals(listOf("one", "plain"), models.map { it.id })
        assertEquals("One Model", models[0].display)
        assertEquals(250_000, models[0].context)
        assertTrue(models[0].vision)
        assertEquals("Plain", models[1].display)
        assertEquals(128_000, models[1].context)
        assertTrue(!models[1].vision)
    }

    private fun fixture(name: String): String =
        checkNotNull(javaClass.classLoader!!.getResource("stream/$name")) { "missing fixture $name" }.readText()

    @Test
    fun `text streams to deltas and result`() {
        server.enqueue(
            MockResponse()
                .setHeader("Content-Type", "text/event-stream")
                .setBody(fixture("text.sse")),
        )
        val events = mutableListOf<StreamEvent>()

        val result = runSuspending { client().streamChat(request()) { events += it } }

        assertEquals(
            listOf(StreamEvent.TextDelta("Hello"), StreamEvent.TextDelta(" world"), StreamEvent.Finished),
            events,
        )
        assertEquals("Hello world", result.content)
        assertTrue(result.toolCalls.isEmpty())

        val sent = server.takeRequest()
        assertEquals("POST", sent.method)
        assertEquals("/v1/chat/completions", sent.path)
        assertEquals("Bearer sk-go-test", sent.getHeader("Authorization"))
        val body = JSONObject(sent.body.readUtf8())
        assertEquals("deepseek-v4-flash", body.getString("model"))
        assertTrue(body.getBoolean("stream"))
        assertEquals("what is strawberry?", body.getJSONArray("messages").getJSONObject(0).getString("content"))
    }

    @Test
    fun `images encode as a text part then image_url parts in order`() {
        server.enqueue(
            MockResponse()
                .setHeader("Content-Type", "text/event-stream")
                .setBody(fixture("text.sse")),
        )
        val message = ChatMessage(
            "user",
            "what is strawberry?",
            images = listOf("AAAA", "BBBB"),
        )

        runSuspending {
            client().streamChat(ChatRequest("deepseek-v4-flash", listOf(message), JSONArray())) {}
        }

        val content = JSONObject(server.takeRequest().body.readUtf8())
            .getJSONArray("messages").getJSONObject(0).getJSONArray("content")
        assertEquals(3, content.length())
        assertEquals("text", content.getJSONObject(0).getString("type"))
        assertEquals("what is strawberry?", content.getJSONObject(0).getString("text"))
        assertEquals("image_url", content.getJSONObject(1).getString("type"))
        assertEquals(
            "data:image/jpeg;base64,AAAA",
            content.getJSONObject(1).getJSONObject("image_url").getString("url"),
        )
        assertEquals("image_url", content.getJSONObject(2).getString("type"))
        assertEquals(
            "data:image/jpeg;base64,BBBB",
            content.getJSONObject(2).getJSONObject("image_url").getString("url"),
        )
    }

    @Test
    fun `no images keeps content a plain string`() {
        server.enqueue(
            MockResponse()
                .setHeader("Content-Type", "text/event-stream")
                .setBody(fixture("text.sse")),
        )

        runSuspending { client().streamChat(request()) {} }

        val content = JSONObject(server.takeRequest().body.readUtf8())
            .getJSONArray("messages").getJSONObject(0).get("content")
        assertTrue(content is String)
        assertEquals("what is strawberry?", content)
    }

    @Test
    fun `tool call fragments assemble`() {
        server.enqueue(
            MockResponse()
                .setHeader("Content-Type", "text/event-stream")
                .setBody(fixture("toolcall.sse")),
        )
        val events = mutableListOf<StreamEvent>()

        val result = runSuspending { client().streamChat(request()) { events += it } }

        assertEquals(
            listOf(
                StreamEvent.TextDelta("Let me look"),
                StreamEvent.ToolCallStart(0),
                StreamEvent.ToolCallArgDelta(0, "{\"url\":\"ht"),
                StreamEvent.ToolCallArgDelta(0, "tp://x.com\"}"),
                StreamEvent.Finished,
            ),
            events,
        )
        val call = result.toolCalls.single()
        assertEquals(0, call.index)
        assertEquals("call_1", call.id)
        assertEquals("visit", call.name)
        assertEquals("http://x.com", JSONObject(call.args).getString("url"))
    }

    @Test
    fun `partial tool_call stream yields no tool call and no crash`() {
        val full = fixture("toolcall-partial.sse")
        val cut = full.indexOf("p://x.com") + 1
        check(cut > 0) { "fixture no longer split mid-arguments" }
        val prefix = full.substring(0, cut)
        // DISCONNECT_DURING_RESPONSE_BODY sends exactly the first half of the body, so pad it
        // until its midpoint lands one byte into the second argument fragment.
        server.enqueue(
            MockResponse()
                .setHeader("Content-Type", "text/event-stream")
                .setBody(full + " ".repeat(2 * prefix.length - full.length))
                .setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY),
        )

        val events = mutableListOf<StreamEvent>()

        val result = runSuspending { client().streamChat(request()) { events += it } }

        // Only the text and the incomplete argument fragment arrived; the call never completed.
        assertEquals(
            listOf(
                StreamEvent.TextDelta("Let me look"),
                StreamEvent.ToolCallStart(0),
                StreamEvent.ToolCallArgDelta(0, "{\"url\":\"htt"),
                StreamEvent.Finished,
            ),
            events,
        )
        assertEquals("Let me look", result.content)
        assertTrue(result.toolCalls.isEmpty())
    }

    @Test
    fun `throwing event callback fails the call instead of hanging`() {
        server.enqueue(
            MockResponse()
                .setHeader("Content-Type", "text/event-stream")
                .setBody(fixture("text.sse")),
        )

        val error = runCatching {
            runSuspending {
                client().streamChat(request()) { throw IllegalStateException("event handler boom") }
            }
        }.exceptionOrNull()

        assertTrue(error is IllegalStateException)
    }

    @Test
    fun `cancelling the caller aborts a stalled call`() {
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        val client = client()

        runBlocking {
            val call = launch(Dispatchers.IO) { client.streamChat(request()) {} }
            // Wait until the request is in flight, then cancel while the server stays silent.
            checkNotNull(server.takeRequest(5, TimeUnit.SECONDS)) { "request never arrived" }
            withTimeout(5_000) { call.cancelAndJoin() }
        }
    }

    @Test
    fun `requests carry the opencode session header`() {
        server.enqueue(
            MockResponse()
                .setHeader("Content-Type", "text/event-stream")
                .setBody(fixture("text.sse")),
        )

        runSuspending { client(sessionId = "sess-1234").streamChat(request()) {} }

        assertEquals("sess-1234", server.takeRequest().getHeader("x-opencode-session"))
    }

    @Test
    fun `error responses surface the server message`() {
        server.enqueue(
            MockResponse()
                .setResponseCode(400)
                .setHeader("Content-Type", "application/json")
                .setBody(
                    "{\"type\":\"error\",\"error\":{\"type\":\"MissingSessionID\"," +
                        "\"message\":\"Request is missing x-opencode-session and cannot be routed efficiently.\"}}",
                ),
        )

        val error = runCatching {
            runSuspending { client().streamChat(request()) {} }
        }.exceptionOrNull()

        assertTrue("expected IOException, got $error", error is IOException)
        val message = error!!.message.orEmpty()
        assertTrue(
            "message should quote the server: $message",
            message.contains("missing x-opencode-session"),
        )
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
        assertTrue("streamChat did not finish", done.await(10, TimeUnit.SECONDS))
        return outcome!!.getOrThrow()
    }
}

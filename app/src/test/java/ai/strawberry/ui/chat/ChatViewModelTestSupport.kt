package ai.strawberry.ui.chat

import ai.strawberry.agent.DerivedAgent
import ai.strawberry.agent.PageCache
import ai.strawberry.agent.ScriptedModel
import ai.strawberry.agent.Tool
import ai.strawberry.agent.ToolResult
import ai.strawberry.agent.TurnChainRunner
import ai.strawberry.approval.ApprovalManager
import ai.strawberry.assist.AssistRequest
import ai.strawberry.browse.AssistGateway
import ai.strawberry.net.ChatModel
import ai.strawberry.net.ChatRequest
import ai.strawberry.net.ChatResult
import ai.strawberry.net.ModelCatalog
import ai.strawberry.net.PendingToolCall
import ai.strawberry.net.StreamEvent
import ai.strawberry.store.AgentStore
import ai.strawberry.store.ApprovalStore
import ai.strawberry.store.ChatStore
import java.io.IOException
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import org.json.JSONObject
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.robolectric.RuntimeEnvironment

internal val TEST_CHAT_CLOCK: Clock =
    Clock.fixed(Instant.parse("2026-12-23T09:30:00Z"), ZoneOffset.UTC)

internal fun testTurnChainViewModel(
    store: ChatStore,
    agents: AgentStore,
    assist: AssistSession,
    scope: CoroutineScope,
    model: ChatModel = ScriptedModel(),
    defaultModel: () -> String = { ModelCatalog.defaultId },
    deriveAgent: (suspend (String) -> DerivedAgent)? = null,
    approvalStore: ApprovalStore? = null,
    approvalManager: ApprovalManager? = null,
    toolFactory: (AssistGateway, PageCache) -> List<Tool> = { _, _ -> emptyList() },
): ChatViewModel = ChatViewModel(
    store = store,
    assist = assist,
    scope = scope,
    defaultModel = defaultModel,
    agents = agents,
    newTurnChain = { gateway ->
        TurnChainRunner(
            store = store,
            agents = agents,
            client = model,
            defaultModel = defaultModel,
            toolFactory = { _, _, cache -> toolFactory(gateway, cache) },
            clock = TEST_CHAT_CLOCK,
            zone = ZoneOffset.UTC,
            approvalStore = approvalStore,
            onApprovalCreated = approvalManager?.let { manager ->
                { approval -> manager.onApprovalCreated(approval) }
            },
        )
    },
    deriveAgent = deriveAgent,
    approvalStore = approvalStore,
    approvalManager = approvalManager,
)

internal class LambdaChatModel(
    private val handler: suspend (ChatRequest, (StreamEvent) -> Unit) -> ChatResult,
) : ChatModel {
    val requests = mutableListOf<ChatRequest>()

    override suspend fun streamChat(req: ChatRequest, onEvent: (StreamEvent) -> Unit): ChatResult {
        requests += req
        return handler(req, onEvent)
    }
}

internal fun sendMessageResult(text: String, id: String = "call_send"): ChatResult = ChatResult(
    "",
    listOf(PendingToolCall(0, id, "send_message", JSONObject().put("text", text).toString())),
)

internal class TestTool(
    override val name: String,
    private val handler: suspend (JSONObject, ai.strawberry.agent.RunContext) -> ToolResult,
) : Tool {
    override fun schema(): JSONObject = JSONObject()
        .put("type", "function")
        .put(
            "function",
            JSONObject()
                .put("name", name)
                .put("description", "Test tool")
                .put("parameters", JSONObject().put("type", "object")),
        )

    override suspend fun execute(
        args: JSONObject,
        ctx: ai.strawberry.agent.RunContext,
    ): ToolResult = handler(args, ctx)
}

abstract class ChatViewModelTestBase {

    protected val url = "https://example.com/cf"
    protected val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    protected val app get() = RuntimeEnvironment.getApplication()

    @After
    fun tearDown() {
        scope.cancel()
    }

    protected fun viewModel(
        assist: AssistSession = FakeAssist(),
        store: ChatStore = ChatStore(app),
        agents: AgentStore = AgentStore(app),
        defaultModel: () -> String = { ModelCatalog.defaultId },
        model: ChatModel = ScriptedModel(),
        toolFactory: (AssistGateway, PageCache) -> List<Tool> = { _, _ -> emptyList() },
    ): ChatViewModel = testTurnChainViewModel(
        store = store,
        agents = agents,
        assist = assist,
        scope = scope,
        model = model,
        defaultModel = defaultModel,
        toolFactory = toolFactory,
    )

    protected fun strawberryId(): Long =
        ChatStore(app).strawberryAgentId()

    protected fun ChatViewModel.await(predicate: (ChatUiState) -> Boolean): ChatUiState =
        runBlocking { withTimeout(5_000) { state.first(predicate) } }
}

internal class FakeAssist : AssistSession {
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
internal class HeldOpenStream : AutoCloseable {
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
                while (socket.getInputStream().read() >= 0) {
                    // keep reading until EOF
                }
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

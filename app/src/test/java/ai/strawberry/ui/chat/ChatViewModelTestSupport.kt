package ai.strawberry.ui.chat

import ai.strawberry.assist.AssistRequest
import ai.strawberry.browse.AssistGateway
import ai.strawberry.store.ChatStore
import java.io.IOException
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

abstract class ChatViewModelTestBase {

    protected val url = "https://example.com/cf"
    protected val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)

    @After
    fun tearDown() {
        scope.cancel()
    }

    protected fun viewModel(
        assist: AssistSession = FakeAssist(),
        store: ChatStore = ChatStore(RuntimeEnvironment.getApplication()),
        defaultModel: () -> String = { ai.strawberry.net.ModelCatalog.defaultId },
        runner: (AssistGateway) -> AgentRunner,
    ): ChatViewModel = ChatViewModel(
        store = store,
        newRunner = runner,
        assist = assist,
        scope = scope,
        defaultModel = defaultModel,
    )

    protected fun strawberryId(): Long =
        ChatStore(RuntimeEnvironment.getApplication()).strawberryAgentId()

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

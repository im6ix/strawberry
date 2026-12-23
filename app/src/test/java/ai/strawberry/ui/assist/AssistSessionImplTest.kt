package ai.strawberry.ui.assist

import ai.strawberry.assist.AssistCoordinator
import ai.strawberry.assist.AssistRequest
import ai.strawberry.browse.AndroidWebViewEngine
import ai.strawberry.browse.ExtractedPage
import ai.strawberry.browse.WebViewResult
import java.util.concurrent.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AssistSessionImplTest {

    private val url = "https://example.com/cf"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)

    @After
    fun tearDown() {
        scope.cancel()
    }

    private class GatedEngine : AndroidWebViewEngine(RuntimeEnvironment.getApplication()) {
        var nextGate = CompletableDeferred<WebViewResult>()
        var loads = 0
        var cancelled = false

        override suspend fun load(url: String, visible: Boolean): WebViewResult {
            loads++
            return try {
                nextGate.await()
            } catch (e: CancellationException) {
                cancelled = true
                throw e
            }
        }
    }

    private fun session(): Pair<AssistSessionImpl, GatedEngine> {
        val engine = GatedEngine()
        val coordinator = AssistCoordinator(engine, scope)
        return AssistSessionImpl(engine, coordinator) to engine
    }

    @Test
    fun `request is pending while the visible page loads and cancel returns false`() = runBlocking {
        val (session, engine) = session()
        var result: Boolean? = null

        val job = launch(Dispatchers.Unconfined) { result = session.request(url) }
        assertEquals(AssistRequest(url), session.pending.value)
        assertEquals(1, engine.loads)

        session.cancel()
        job.join()

        assertEquals(false, result)
        assertNull(session.pending.value)
    }

    @Test
    fun `continue returns to the waiting run while the visible load is still active`() = runBlocking {
        val (session, engine) = session()
        var result: Boolean? = null

        val job = launch(Dispatchers.Unconfined) { result = session.request(url) }
        assertEquals(AssistRequest(url), session.pending.value)
        assertEquals(1, engine.loads)

        session.continueAfterHuman()
        withTimeout(2_000) { job.join() }

        assertEquals(true, result)
        assertTrue("the polling visible load must be cancelled", engine.cancelled)
        assertNull(session.pending.value)
    }

    @Test
    fun `assist tap retries after a blocked visible load and resumes on clean`() = runBlocking {
        val (session, engine) = session()
        var result: Boolean? = null

        val job = launch(Dispatchers.Unconfined) { result = session.request(url) }
        assertEquals(AssistRequest(url), session.pending.value)

        engine.nextGate.complete(WebViewResult.Blocked("captcha"))
        assertNull("a still-blocked page stays pending", result)

        engine.nextGate = CompletableDeferred()
        session.onAssistTapped()
        assertEquals(2, engine.loads)

        engine.nextGate.complete(
            WebViewResult.Extracted(ExtractedPage("", url, "Cleared", "text", emptyList())),
        )
        job.join()

        assertEquals(true, result)
        assertNull(session.pending.value)
    }
}

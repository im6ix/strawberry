package ai.strawberry.assist

import ai.strawberry.browse.AndroidWebViewEngine
import ai.strawberry.browse.ExtractedPage
import ai.strawberry.browse.WebViewResult
import android.content.Context
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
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
class AssistCoordinatorTest {

    private val url = "https://example.com/cf"

    private class FakeEngine(context: Context) : AndroidWebViewEngine(context) {
        val loads = mutableListOf<Pair<String, Boolean>>()
        var result: WebViewResult = WebViewResult.Error("unset")
        var gate: CompletableDeferred<WebViewResult>? = null
        var cancelled = false

        override suspend fun load(url: String, visible: Boolean): WebViewResult {
            loads += url to visible
            return try {
                gate?.await() ?: result
            } catch (e: CancellationException) {
                cancelled = true
                throw e
            }
        }
    }

    private fun engine(): FakeEngine =
        FakeEngine(RuntimeEnvironment.getApplication()).apply {
            result = WebViewResult.Extracted(ExtractedPage("", url, "Cleared", "text", emptyList()))
        }

    @Test
    fun `request starts the visible load and resumes true when the human clears it`() = runBlocking {
        val engine = engine().apply { gate = CompletableDeferred() }
        val coordinator = AssistCoordinator(engine, this)

        var returned: Boolean? = null
        val waiter = launch { returned = coordinator.request(url) }

        val assist = coordinator.request.first { it != null }!!
        yield()
        assertEquals(url, assist.url)
        assertEquals("the pending page is loading in the visible WebView", listOf(url to true), engine.loads)
        assertNull(returned)
        assertTrue(waiter.isActive)

        engine.gate!!.complete(engine.result)
        waiter.join()

        assertEquals(true, returned)
        assertNull(coordinator.request.value)
    }

    @Test
    fun `tapping while the visible load is in flight does not start a second load`() = runBlocking {
        val engine = engine().apply { gate = CompletableDeferred() }
        val coordinator = AssistCoordinator(engine, this)

        var returned: Boolean? = null
        val waiter = launch { returned = coordinator.request(url) }
        coordinator.request.first { it != null }

        coordinator.onAssistTapped()
        coordinator.onAssistTapped()
        yield()

        assertEquals(listOf(url to true), engine.loads)

        engine.gate!!.complete(engine.result)
        waiter.join()
        assertEquals(true, returned)
    }

    @Test
    fun `cancel returns false and aborts the waiting visible load`() = runBlocking {
        val engine = engine().apply { gate = CompletableDeferred() }
        val coordinator = AssistCoordinator(engine, this)

        var returned: Boolean? = null
        val waiter = launch { returned = coordinator.request(url) }
        coordinator.request.first { it != null }
        yield()

        coordinator.cancel()
        waiter.join()
        yield()

        assertEquals(false, returned)
        assertTrue("in-flight page load should be cancelled", engine.cancelled)
        assertNull(coordinator.request.value)
    }

    @Test
    fun `Continue resumes the waiting run while the visible load is still polling`() = runBlocking {
        val engine = engine().apply { gate = CompletableDeferred() }
        val coordinator = AssistCoordinator(engine, this)

        var returned: Boolean? = null
        val waiter = launch { returned = coordinator.request(url) }
        coordinator.request.first { it != null }
        yield()
        assertEquals(listOf(url to true), engine.loads)

        coordinator.resume(cleared = true)
        withTimeout(2_000) { waiter.join() }

        assertEquals(true, returned)
        assertTrue("the polling visible load must be cancelled so the run can reload", engine.cancelled)
        assertNull(coordinator.request.value)
    }

    @Test
    fun `a blocked result stays pending so Continue can retry`() = runBlocking {
        val engine = engine().apply { result = WebViewResult.Blocked("captcha") }
        val coordinator = AssistCoordinator(engine, this)

        var returned: Boolean? = null
        val waiter = launch { returned = coordinator.request(url) }
        coordinator.request.first { it != null }
        yield()

        assertNull("a still-blocked page must not fail the assist request", returned)
        assertEquals(listOf(url to true), engine.loads)

        // Allow a retry after the first attempt finishes.
        engine.gate = CompletableDeferred()
        coordinator.onAssistTapped()
        yield()
        engine.gate!!.complete(WebViewResult.Extracted(ExtractedPage("", url, "Cleared", "text", emptyList())))
        waiter.join()

        assertEquals(true, returned)
        assertNull(coordinator.request.value)
    }
}

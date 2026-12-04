package ai.strawberry.ui

import ai.strawberry.assist.AssistCoordinator
import ai.strawberry.assist.AssistRequest
import ai.strawberry.browse.AndroidWebViewEngine
import ai.strawberry.browse.ExtractedPage
import ai.strawberry.browse.WebViewResult
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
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

    private fun session(): Pair<AssistSessionImpl, AndroidWebViewEngine> {
        val engine = object : AndroidWebViewEngine(RuntimeEnvironment.getApplication()) {
            override suspend fun load(url: String, visible: Boolean): WebViewResult =
                WebViewResult.Extracted(ExtractedPage("", url, "Cleared", "text", emptyList()))
        }
        val coordinator = AssistCoordinator(engine, scope)
        return AssistSessionImpl(engine, coordinator) to engine
    }

    @Test
    fun `request pending and cancel delegate to the coordinator`() = runBlocking {
        val (session, _) = session()
        var result: Boolean? = null

        val job = launch(Dispatchers.Unconfined) { result = session.request(url) }
        assertEquals(AssistRequest(url), session.pending.value)

        session.cancel()
        job.join()

        assertEquals(false, result)
        assertNull(session.pending.value)
    }

    @Test
    fun `assist tap delegates to the coordinator`() = runBlocking {
        val (session, _) = session()
        var result: Boolean? = null

        val job = launch(Dispatchers.Unconfined) { result = session.request(url) }
        assertEquals(AssistRequest(url), session.pending.value)

        session.onAssistTapped()
        job.join()

        assertEquals(true, result)
        assertNull(session.pending.value)
    }
}

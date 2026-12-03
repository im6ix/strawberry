package ai.strawberry.assist

import ai.strawberry.browse.AndroidWebViewEngine
import ai.strawberry.browse.ExtractedPage
import ai.strawberry.browse.WebViewResult
import android.content.Context
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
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

        override suspend fun load(url: String, visible: Boolean): WebViewResult {
            loads += url to visible
            return result
        }
    }

    private fun engine(): FakeEngine =
        FakeEngine(RuntimeEnvironment.getApplication()).apply {
            result = WebViewResult.Extracted(ExtractedPage("", url, "Cleared", "text", emptyList()))
        }

    @Test
    fun `request pauses until assist state set and returns true`() = runBlocking {
        val engine = engine()
        val coordinator = AssistCoordinator(engine, this)

        var returned: Boolean? = null
        val waiter = launch { returned = coordinator.request(url) }

        val assist = coordinator.request.first { it != null }!!
        assertEquals(url, assist.url)
        assertNull(returned)
        assertTrue(waiter.isActive)

        coordinator.onAssistTapped()
        waiter.join()

        assertEquals(true, returned)
        assertEquals(listOf(url to true), engine.loads)
        assertNull(coordinator.request.value)
    }

    @Test
    fun `cancel returns false`() = runBlocking {
        val engine = engine()
        val coordinator = AssistCoordinator(engine, this)

        var returned: Boolean? = null
        val waiter = launch { returned = coordinator.request(url) }

        coordinator.request.first { it != null }
        coordinator.cancel()
        waiter.join()

        assertEquals(false, returned)
        assertEquals(0, engine.loads.size)
        assertNull(coordinator.request.value)
    }
}

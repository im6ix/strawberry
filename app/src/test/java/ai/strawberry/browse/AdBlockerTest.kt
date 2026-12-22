package ai.strawberry.browse

import android.net.Uri
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AdBlockerTest {

    private val app get() = RuntimeEnvironment.getApplication()

    private class FakeRequest(private val rawUrl: String) : WebResourceRequest {
        override fun getUrl(): Uri = Uri.parse(rawUrl)
        override fun isForMainFrame(): Boolean = false
        override fun isRedirect(): Boolean = false
        override fun hasGesture(): Boolean = false
        override fun getMethod(): String = "GET"
        override fun getRequestHeaders(): MutableMap<String, String> = mutableMapOf()
    }

    @Test
    fun `blocks bundled ad hosts and subdomains but not lookalikes`() {
        val blocker = AdBlocker.fromContext(app)

        assertTrue(blocker.isBlocked("https://doubleclick.net/pixel"))
        assertTrue(blocker.isBlocked("https://pagead2.googlesyndication.com/pagead/js/adsbygoogle.js"))
        assertTrue(blocker.isBlocked("https://static.criteo.net/js/loader.js"))
        assertTrue(!blocker.isBlocked("https://notdoubleclick.net/app.js"))
        assertTrue(!blocker.isBlocked("https://example.com/article"))
    }

    @Test
    fun `blocked response is an empty 204`() {
        val response = AdBlocker.fromContext(app).blockedResponse()

        assertEquals(204, response.statusCode)
        assertEquals("text/plain", response.mimeType)
        assertEquals(0, response.data.readBytes().size)
    }

    @Test
    fun `webview client blocks ad requests and injects cosmetic css on load`() {
        val engine = AndroidWebViewEngine(app)
        val view = engine.webView()
        val shadow = Shadows.shadowOf(view)
        val client = shadow.webViewClient
        assertNotNull("engine installs a client for manual navigation too", client)

        val blocked = client.shouldInterceptRequest(
            view,
            FakeRequest("https://securepubads.g.doubleclick.net/tag/js/gpt.js"),
        )
        val allowed = client.shouldInterceptRequest(
            view,
            FakeRequest("https://example.com/main.js"),
        )

        assertNotNull(blocked)
        assertEquals(204, blocked!!.statusCode)
        assertNull(allowed)

        client.onPageFinished(view, "https://example.com")
        val script = shadow.lastEvaluatedJavascript.orEmpty()
        assertTrue("expected cosmetic style injection, was $script", script.contains("strawberry-adblock-style"))
        assertTrue(script.contains("adsbygoogle"))
    }
}

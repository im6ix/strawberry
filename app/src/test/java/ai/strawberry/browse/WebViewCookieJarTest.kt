package ai.strawberry.browse

import android.webkit.CookieManager
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class WebViewCookieJarTest {

    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        CookieManager.getInstance().removeAllCookies(null)
        CookieManager.getInstance().flush()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun `webview login cookie is sent on fast fetch`() {
        val url = server.url("/private")
        CookieManager.getInstance().setCookie(url.toString(), "session=abc; Path=/")
        CookieManager.getInstance().flush()
        server.enqueue(MockResponse().setResponseCode(200).setBody("<html><body>members</body></html>"))

        val client = OkHttpClient.Builder().cookieJar(WebViewCookieJar()).build()
        val result = runBlocking { FastFetcher(client).fetch(url.toString()) }

        assertTrue("expected Html, was $result", result is FastFetchResult.Html)
        val sent = server.takeRequest()
        assertTrue(
            "expected cookie header, was ${sent.getHeader("Cookie")}",
            sent.getHeader("Cookie").orEmpty().contains("session=abc"),
        )
    }

    @Test
    fun `fast fetch set-cookie is saved back into webview cookies`() {
        val url = server.url("/login")
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Set-Cookie", "token=xyz; Path=/")
                .setBody("<html><body>ok</body></html>"),
        )

        val client = OkHttpClient.Builder().cookieJar(WebViewCookieJar()).build()
        runBlocking { FastFetcher(client).fetch(url.toString()) }

        val stored = CookieManager.getInstance().getCookie(url.toString()).orEmpty()
        assertTrue("expected token cookie, was $stored", stored.contains("token=xyz"))
    }
}

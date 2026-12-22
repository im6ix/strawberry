package ai.strawberry.browse

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.coroutines.Continuation
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.startCoroutine
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class FastFetcherTest {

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

    private fun fetch(
        url: String = server.url("/page").toString(),
        client: OkHttpClient = OkHttpClient(),
    ): FastFetchResult = runSuspending { FastFetcher(client).fetch(url) }

    @Test
    fun `200 body returned verbatim`() {
        val html = "<!doctype html><html><body><h1>Strawberries</h1><p>café — verbatim ✓</p></body></html>"
        server.enqueue(MockResponse().setResponseCode(200).setBody(html))

        assertEquals(FastFetchResult.Html(html, 200), fetch())

        val request = server.takeRequest()
        assertEquals("GET", request.method)
        assertEquals(
            "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) " +
                "Chrome/131.0.0.0 Mobile Safari/537.36",
            request.getHeader("User-Agent"),
        )
    }

    @Test
    fun `404 becomes error`() {
        server.enqueue(MockResponse().setResponseCode(404).setBody("not found"))

        val result = fetch()

        assertTrue("expected Error, was $result", result is FastFetchResult.Error)
        assertTrue((result as FastFetchResult.Error).reason.contains("404"))
    }

    @Test
    fun `redirects are followed`() {
        server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", "/final"))
        server.enqueue(MockResponse().setResponseCode(200).setBody("<html>final</html>"))

        val result = fetch()

        assertEquals(FastFetchResult.Html("<html>final</html>", 200), result)
        server.takeRequest()
        assertEquals("/final", server.takeRequest().path)
    }

    @Test
    fun `body capped at 2mb`() {
        server.enqueue(MockResponse().setResponseCode(200).setBody("a".repeat(3 * 1024 * 1024)))

        val result = fetch()

        assertTrue("expected Html, was $result", result is FastFetchResult.Html)
        assertEquals(2 * 1024 * 1024, (result as FastFetchResult.Html).html.length)
    }

    @Test
    fun `server never responds becomes error within timeout`() {
        val client = OkHttpClient.Builder().callTimeout(1, TimeUnit.SECONDS).build()
        val started = System.nanoTime()

        val result = fetch(client = client)
        val elapsedMs = (System.nanoTime() - started) / 1_000_000

        assertTrue("expected Error, was $result", result is FastFetchResult.Error)
        assertTrue("fetch took ${elapsedMs}ms", elapsedMs < 5_000)
    }

    @Test
    fun `per-call timeout applies even with a shared default client`() {
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        val started = System.nanoTime()

        val result = runSuspending {
            FastFetcher(OkHttpClient(), callTimeoutMs = 500).fetch(server.url("/slow").toString())
        }
        val elapsedMs = (System.nanoTime() - started) / 1_000_000

        assertTrue("expected Error, was $result", result is FastFetchResult.Error)
        assertTrue("fetch took ${elapsedMs}ms", elapsedMs < 5_000)
    }

    @Test
    fun `cancelling fetch aborts the in-flight HTTP call`() = runBlocking {
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        val fetcher = FastFetcher(OkHttpClient())

        val job = launch(Dispatchers.IO) { fetcher.fetch(server.url("/held").toString()) }
        checkNotNull(server.takeRequest(5, TimeUnit.SECONDS)) { "request never arrived" }
        withTimeout(5_000) { job.cancelAndJoin() }

        assertTrue(job.isCancelled)
    }

    @Test
    fun `malformed url becomes error`() {
        val result = fetch(url = "http://exa mple.com/")

        assertTrue("expected Error, was $result", result is FastFetchResult.Error)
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
        assertTrue("fetch did not finish", done.await(10, TimeUnit.SECONDS))
        return outcome!!.getOrThrow()
    }
}

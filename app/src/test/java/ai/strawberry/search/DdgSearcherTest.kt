package ai.strawberry.search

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
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class DdgSearcherTest {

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

    private fun searcher() = DdgSearcher(OkHttpClient(), server.url("/lite/?q=").toString())

    private fun fixture(name: String): String =
        checkNotNull(javaClass.classLoader!!.getResource("ddg/$name")) { "missing fixture $name" }.readText()

    @Test
    fun `parses up to 10 hits with title url snippet`() {
        server.enqueue(MockResponse().setResponseCode(200).setBody(fixture("results.html")))

        val result = runSuspending { searcher().search("android battery life") }

        assertEquals(10, result.hits.size)
        assertEquals("Battery life tips for Android", result.hits[0].title)
        assertEquals("https://support.google.com/android/answer/7664352", result.hits[0].url)
        assertTrue(result.hits[0].snippet.startsWith("Improve your Android battery life"))
        assertEquals(10, result.hits.map { it.url }.distinct().size)
        assertNull(result.note)
    }

    @Test
    fun `anomaly page returns zero hits and error note`() {
        server.enqueue(MockResponse().setResponseCode(202).setBody(fixture("anomaly.html")))

        val result = runSuspending { searcher().search("android battery life") }

        assertTrue("expected no hits, was ${result.hits}", result.hits.isEmpty())
        assertNotNull("expected an error note", result.note)
        assertTrue("note should mention failure, was '${result.note}'", result.note!!.contains("failed"))
    }

    @Test
    fun `search timeout returns failure note instead of hanging`() {
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        val started = System.nanoTime()

        val result = runSuspending {
            DdgSearcher(OkHttpClient(), server.url("/lite/?q=").toString(), callTimeoutMs = 500)
                .search("android battery life")
        }
        val elapsedMs = (System.nanoTime() - started) / 1_000_000

        assertTrue(result.hits.isEmpty())
        assertNotNull(result.note)
        assertTrue(result.note!!.contains("failed"))
        assertTrue("search took ${elapsedMs}ms", elapsedMs < 5_000)
    }

    @Test
    fun `cancelling search aborts the in-flight HTTP call`() = runBlocking {
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        val searcher = DdgSearcher(OkHttpClient(), server.url("/lite/?q=").toString())

        val job = launch(Dispatchers.IO) { searcher.search("android battery life") }
        checkNotNull(server.takeRequest(5, TimeUnit.SECONDS)) { "request never arrived" }
        withTimeout(5_000) { job.cancelAndJoin() }

        assertTrue(job.isCancelled)
    }

    @Test
    fun `blank query encodes safely`() {
        server.enqueue(MockResponse().setResponseCode(200).setBody(fixture("results.html")))

        val result = runSuspending { searcher().search("") }

        assertTrue("expected hits, was $result", result.hits.isNotEmpty())
        assertEquals("/lite/?q=", server.takeRequest().path)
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
        assertTrue("search did not finish", done.await(10, TimeUnit.SECONDS))
        return outcome!!.getOrThrow()
    }
}

package ai.strawberry.browse

import ai.strawberry.agent.ActivityEvent
import ai.strawberry.agent.PageCache
import ai.strawberry.assist.AssistCoordinator
import android.content.Context
import java.io.IOException
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Real FetchEngine + real AssistCoordinator human handoff for both captcha and login pages. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class HumanHandoffTest {

    private val url = "https://example.com/private"

    private val captchaHtml = """
        <html><body><div class="g-recaptcha" data-sitekey="x"></div>
        <p>Please solve the captcha</p></body></html>
    """.trimIndent()

    private val loginHtml = """
        <html><head><title>Sign in</title></head><body>
        <h1>Sign in</h1><form action="/login">
        <input type="email" name="email">
        <input type="password" name="password">
        <button type="submit">Log in</button>
        </form></body></html>
    """.trimIndent()

    private class ScriptedWeb(context: Context) : AndroidWebViewEngine(context) {
        val loads = mutableListOf<Pair<String, Boolean>>()
        private val results = ArrayDeque<WebViewResult>()

        fun enqueue(vararg scripted: WebViewResult) {
            results.addAll(scripted)
        }

        override suspend fun load(url: String, visible: Boolean): WebViewResult {
            loads += url to visible
            return results.removeFirst()
        }
    }

    private fun fastFetcher(html: String): FastFetcher = FastFetcher(
        OkHttpClient.Builder().addInterceptor { chain ->
            Response.Builder()
                .request(chain.request())
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("fake")
                .body(html.toResponseBody("text/html".toMediaType()))
                .build()
        }.build(),
    )

    private fun runHandoff(initialHtml: String, blockedReason: String, clearedTitle: String) = runBlocking {
        val engine = ScriptedWeb(RuntimeEnvironment.getApplication())
        val cleared = ExtractedPage("", url, clearedTitle, "the real page after human verification", emptyList())
        // 1 hidden WebView probe, 2 coordinator's visible human load, 3 hidden post-assist reload.
        engine.enqueue(
            WebViewResult.Blocked(blockedReason),
            WebViewResult.Extracted(cleared),
            WebViewResult.Extracted(cleared),
        )
        val coordinator = AssistCoordinator(engine, this)
        val events = mutableListOf<ActivityEvent>()
        val fetchEngine = FetchEngine(
            fast = fastFetcher(initialHtml),
            web = engine,
            detector = ChallengeDetector(),
            cache = PageCache(),
            assist = coordinator,
        )

        val outcome = fetchEngine.fetch(url, events::add)

        val page = (outcome as PageOutcome.Extracted).page
        assertEquals(clearedTitle, page.title)
        assertEquals(listOf(ActivityEvent.Stuck(url), ActivityEvent.Resumed(url)), events)
        assertEquals(
            "hidden probe then visible human handoff(s)",
            listOf(url to false, url to true, url to false),
            engine.loads,
        )
    }

    @Test
    fun `captcha page pauses for visible handoff and resumes after it clears`() {
        runHandoff(captchaHtml, "captcha", "Cleared captcha page")
    }

    @Test
    fun `login page pauses for visible handoff and resumes after authentication`() {
        runHandoff(loginHtml, "login required", "Members area")
    }
}

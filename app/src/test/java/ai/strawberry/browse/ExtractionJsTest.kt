package ai.strawberry.browse

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.mozilla.javascript.Context
import org.mozilla.javascript.Scriptable
import org.mozilla.javascript.ScriptableObject
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ExtractionJsTest {

    @Test
    fun `bridge payload json round-trips`() {
        val stubDom = """
            var capturedPayload = null;
            var StrawberryExtract = {
                post: function (payload) { capturedPayload = payload; },
                error: function (message) { throw new Error(message); }
            };
            var big = "";
            for (var i = 0; i < 20000; i++) big += "x";
            var document = {
                title: "Strawberry season",
                body: { innerText: big },
                querySelectorAll: function (selector) {
                    var anchors = [];
                    for (var i = 0; i < 40; i++) {
                        anchors.push({
                            textContent: "Link " + i,
                            href: "https://example.com/p/" + i
                        });
                    }
                    return anchors;
                }
            };
        """.trimIndent()

        val payload = runSnippet(stubDom)

        assertEquals(payload, runBridge(stubDom))
        // Raw payload first: a JS-side cap regression must fail even though pageFrom re-clamps.
        val raw = JSONObject(payload)
        assertEquals(PageTextExtractor.MAX_TEXT_CHARS, raw.getString("text").length)
        assertEquals(PageTextExtractor.MAX_LINKS, raw.getJSONArray("links").length())

        val page = ExtractionJs.pageFrom(payload, "https://example.com/article")
        assertEquals("Strawberry season", page.title)
        assertEquals(PageTextExtractor.MAX_TEXT_CHARS, page.text.length)
        assertEquals(PageTextExtractor.MAX_LINKS, page.links.size)
        assertEquals("Link 0", page.links.first().text)
        assertEquals("https://example.com/p/0", page.links.first().url)
        assertEquals("https://example.com/p/29", page.links.last().url)
    }

    // Rhino (test-only) runs the same JS the WebView injects, against a stub DOM.
    private fun runSnippet(stubDom: String): String =
        withScope(stubDom) { cx, scope ->
            cx.evaluateString(scope, ExtractionJs.SNIPPET, "snippet", 1, null) as String
        }

    private fun runBridge(stubDom: String): String =
        withScope(stubDom) { cx, scope ->
            cx.evaluateString(scope, ExtractionJs.BRIDGE, "bridge", 1, null)
            ScriptableObject.getProperty(scope, "capturedPayload") as String
        }

    @Suppress("DEPRECATION")
    private fun <T> withScope(stubDom: String, block: (Context, Scriptable) -> T): T {
        val cx = Context.enter()
        try {
            // Interpreted mode: Rhino 1.8's invokedynamic compiler trips over Robolectric's sandbox.
            cx.optimizationLevel = -1
            val scope = cx.initStandardObjects()
            cx.evaluateString(scope, stubDom, "stub-dom", 1, null)
            return block(cx, scope)
        } finally {
            Context.exit()
        }
    }
}

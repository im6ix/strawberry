package ai.strawberry.browse

import org.json.JSONArray
import org.json.JSONObject

/**
 * JS injected into the offscreen WebView. Caps mirror [PageTextExtractor] exactly so the
 * WebView tier never hands the model more text or links than the fast tier does.
 */
object ExtractionJs {

    const val BRIDGE_NAME = "StrawberryExtract"

    /** DOM -> JSON payload string: `{title, text, links:[{text,url}]}`. ES5 only, for the Rhino test. */
    val SNIPPET: String = """
        (function () {
          var MAX_TEXT = ${PageTextExtractor.MAX_TEXT_CHARS};
          var MAX_LINKS = ${PageTextExtractor.MAX_LINKS};
          function clean(value) {
            return String(value == null ? "" : value).replace(/\s+/g, " ").trim();
          }
          function capped(value, max) {
            var text = clean(value);
            return text.length > max ? text.slice(0, max).trim() : text;
          }
          var body = document.body;
          var rawText = body ? (body.innerText || body.textContent || "") : "";
          var links = [];
          var seen = {};
          var anchors = document.querySelectorAll ? document.querySelectorAll("a[href]") : [];
          for (var i = 0; i < anchors.length && links.length < MAX_LINKS; i++) {
            var url = anchors[i].href || "";
            if (!url || seen[url]) continue;
            seen[url] = true;
            links.push({ text: capped(anchors[i].textContent, 500), url: url });
          }
          return JSON.stringify({
            title: capped(document.title, 500),
            text: capped(rawText, MAX_TEXT),
            links: links
          });
        })()
    """.trimIndent()

    /** Injection glue: runs [SNIPPET] and hands the payload to the engine's JS interface. */
    val BRIDGE: String = """
        (function () {
          try {
            $BRIDGE_NAME.post($SNIPPET);
          } catch (e) {
            $BRIDGE_NAME.error(String(e));
          }
        })();
    """.trimIndent()

    /** Maps the bridge payload to the shared page type; caps enforced again at the trust boundary. */
    fun pageFrom(payload: String, url: String): ExtractedPage {
        val json = JSONObject(payload)
        val rawLinks = json.optJSONArray("links") ?: JSONArray()
        val links = buildList {
            for (i in 0 until rawLinks.length()) {
                val link = rawLinks.optJSONObject(i) ?: continue
                val href = link.optString("url")
                if (href.isEmpty()) continue
                add(LinkRef(text = link.optString("text"), url = href))
            }
        }
        return ExtractedPage(
            pageId = "",
            url = url,
            title = json.optString("title"),
            text = json.optString("text").take(PageTextExtractor.MAX_TEXT_CHARS),
            links = links.take(PageTextExtractor.MAX_LINKS),
        )
    }
}

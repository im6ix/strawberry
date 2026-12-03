package ai.strawberry.search

import java.io.IOException
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.jsoup.Jsoup

data class SearchHit(val title: String, val url: String, val snippet: String)

data class SearchResult(val hits: List<SearchHit>, val note: String? = null)

/**
 * Keyless DuckDuckGo seed using the lite HTML endpoint. Any network, HTTP or
 * markup anomaly returns zero hits plus a note so a run can continue.
 */
class DdgSearcher(
    private val client: OkHttpClient,
    private val endpoint: String = "https://lite.duckduckgo.com/lite/?q=",
) {

    suspend fun search(query: String): SearchResult {
        val url = endpoint + URLEncoder.encode(query, Charsets.UTF_8.name())
        // Bad URLs fail at Request.Builder; return them as data so no caller sees an exception.
        val request = try {
            Request.Builder().url(url).header("User-Agent", MOBILE_UA).build()
        } catch (e: IllegalArgumentException) {
            return SearchResult(emptyList(), "search failed: bad url: ${e.message}")
        }

        return suspendCoroutine { continuation ->
            client.newCall(request).enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    continuation.resume(SearchResult(emptyList(), "search failed: ${e.message ?: "network error"}"))
                }

                override fun onResponse(call: Call, response: Response) {
                    response.use {
                        if (!it.isSuccessful) {
                            continuation.resume(SearchResult(emptyList(), "search failed: HTTP ${it.code}"))
                            return
                        }
                        val html = try {
                            it.body?.string().orEmpty()
                        } catch (e: IOException) {
                            continuation.resume(SearchResult(emptyList(), "search failed: ${e.message ?: "read error"}"))
                            return
                        }
                        continuation.resume(parse(html))
                    }
                }
            })
        }
    }

    private fun parse(html: String): SearchResult {
        val hits = try {
            parseHits(html)
        } catch (e: Exception) {
            return SearchResult(emptyList(), "search failed: ${e.message ?: "parse error"}")
        }
        if (hits.isEmpty()) {
            return SearchResult(emptyList(), "search failed: no results (possible captcha or rate limit)")
        }
        return SearchResult(hits)
    }

    private fun parseHits(html: String): List<SearchHit> {
        val hits = LinkedHashMap<String, SearchHit>()
        for (row in Jsoup.parse(html).select("tr")) {
            val link = row.selectFirst("a.result-link") ?: continue
            val title = link.text().trim()
            val url = targetUrl(link.attr("href").trim())
            if (title.isEmpty() || url.isEmpty() || hits.containsKey(url)) continue
            val snippet = (row.selectFirst("td.result-snippet")
                ?: row.nextElementSibling()?.selectFirst("td.result-snippet"))
                ?.text()?.trim().orEmpty()
            hits[url] = SearchHit(title, url, snippet)
            if (hits.size == MAX_HITS) break
        }
        return hits.values.toList()
    }

    /**
     * Lite wraps hits in protocol-relative `/l/?uddg=` redirects. Unwrap to the
     * real target so hits are directly visitable and dedup sees one URL.
     */
    private fun targetUrl(href: String): String {
        val absolute = if (href.startsWith("//")) "https:$href" else href
        val encoded = runCatching { URI(absolute).rawQuery }
            .getOrNull()
            ?.split("&")
            ?.firstOrNull { it.startsWith("uddg=") }
            ?.substringAfter("uddg=")
            ?: return absolute
        return runCatching { URLDecoder.decode(encoded, Charsets.UTF_8.name()) }
            .getOrNull()
            ?.takeIf { it.startsWith("http") }
            ?: absolute
    }

    private companion object {
        const val MAX_HITS = 10
        const val MOBILE_UA =
            "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) " +
                "Chrome/131.0.0.0 Mobile Safari/537.36"
    }
}

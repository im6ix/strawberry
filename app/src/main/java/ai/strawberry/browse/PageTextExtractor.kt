package ai.strawberry.browse

import org.jsoup.Jsoup
import org.jsoup.nodes.Document

object PageTextExtractor {

    const val MAX_TEXT_CHARS = 12_000
    const val MAX_LINKS = 30

    fun extract(html: String, baseUrl: String): PageText {
        val doc = Jsoup.parse(html, baseUrl)
        doc.select("script, style, nav, header, footer").remove()
        // Element.text() already normalizes whitespace; cap before any further copy so a 5MB page
        // only ever builds one oversized string.
        val text = doc.body().text().take(MAX_TEXT_CHARS).trim()
        return PageText(title = doc.title().trim(), text = text, links = extractLinks(doc))
    }

    private fun extractLinks(doc: Document): List<LinkRef> {
        val seen = HashSet<String>()
        val links = ArrayList<LinkRef>(MAX_LINKS)
        for (anchor in doc.select("a[href]")) {
            val url = anchor.absUrl("href")
            if (url.isEmpty() || !seen.add(url)) continue
            links += LinkRef(anchor.text().trim(), url)
            if (links.size == MAX_LINKS) break
        }
        return links
    }
}

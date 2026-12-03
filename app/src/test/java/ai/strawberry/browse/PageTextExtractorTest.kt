package ai.strawberry.browse

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PageTextExtractorTest {

    private fun fixture(name: String): String =
        checkNotNull(javaClass.classLoader!!.getResource("pages/$name")) { "missing fixture $name" }.readText()

    @Test
    fun `title and body text extracted, nav links excluded from text`() {
        val page = PageTextExtractor.extract(fixture("article.html"), "https://example.com/posts/one")

        assertEquals("Strawberry Fields Forever", page.title)
        assertTrue(page.text.contains("The Strawberry Dispatch"))
        assertTrue(page.text.contains("Strawberries are red. They grow in fields."))
        assertFalse(page.text.contains("Site header boilerplate"))
        assertFalse(page.text.contains("News"))
        assertFalse(page.text.contains("Copyright boilerplate"))
        assertFalse(page.text.contains("document.write"))
    }

    @Test
    fun `relative links resolve against baseUrl`() {
        val page = PageTextExtractor.extract(fixture("article.html"), "https://example.com/posts/one")

        assertEquals(
            listOf(
                LinkRef("the garden guide", "https://example.com/garden"),
                LinkRef("berry notes", "https://example.org/berries"),
                LinkRef("garden tips", "https://example.com/garden#tips"),
            ),
            page.links,
        )
    }

    @Test
    fun `text capped at 12000 chars`() {
        val html = "<html><body><p>" + "strawberry ".repeat(2_000) + "</p></body></html>"

        val page = PageTextExtractor.extract(html, "https://example.com/")

        assertEquals(12_000, page.text.length)
    }

    @Test
    fun `links capped at 30`() {
        val anchors = (1..40).joinToString("") { "<a href=\"/page/$it\">Page $it</a>" }
        val html = "<html><body><p>$anchors</p></body></html>"

        val page = PageTextExtractor.extract(html, "https://example.com/")

        assertEquals(30, page.links.size)
        assertEquals("https://example.com/page/1", page.links.first().url)
        assertEquals("https://example.com/page/30", page.links.last().url)
    }

    @Test
    fun `extract caps 5MB synthetic html`() {
        val html = "<html><head><title>Big</title></head><body><p>" +
            "strawberry ".repeat(5 * 1024 * 1024 / 11) +
            "</p></body></html>"
        assertTrue("fixture is only ${html.length} chars", html.length >= 5 * 1024 * 1024)

        val started = System.nanoTime()
        val page = PageTextExtractor.extract(html, "https://example.com/")
        val elapsedMs = (System.nanoTime() - started) / 1_000_000

        assertEquals("Big", page.title)
        assertEquals(12_000, page.text.length)
        assertTrue("extraction took ${elapsedMs}ms", elapsedMs < 2_000)
    }
}

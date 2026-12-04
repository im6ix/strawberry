package ai.strawberry.ui

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MarkdownTextTest {

    private val codeBg = Color(0xFF252821)
    private val link = Color(0xFF9DB89B)

    @Test
    fun `heading parses to a level and text`() {
        val heading = parseMarkdown("# Best options", codeBg, link).single() as MdBlock.Heading

        assertEquals(1, heading.level)
        assertEquals("Best options", heading.text.text)
    }

    @Test
    fun `bullet parses to a list item`() {
        val bullet = parseMarkdown("- Keychron V6 Max", codeBg, link).single() as MdBlock.Bullet

        assertEquals("Keychron V6 Max", bullet.text.text)
    }

    @Test
    fun `quote parses to a quote block`() {
        val quote = parseMarkdown("> Owner reviews agree", codeBg, link).single() as MdBlock.Quote

        assertEquals("Owner reviews agree", quote.text.text)
    }

    @Test
    fun `fenced code keeps its language and body verbatim`() {
        val code = parseMarkdown("```kotlin\nval x = 1\n```", codeBg, link).single() as MdBlock.Code

        assertEquals("kotlin", code.language)
        assertEquals("val x = 1", code.code)
    }

    @Test
    fun `inline link keeps the label and carries a link annotation`() {
        val paragraph = parseMarkdown(
            "Read [the source](https://example.com/review).",
            codeBg,
            link,
        ).single() as MdBlock.Paragraph

        assertEquals("Read the source.", paragraph.text.text)
        assertTrue(paragraph.text.getLinkAnnotations(0, paragraph.text.length).isNotEmpty())
    }

    @Test
    fun `bold span is weighted`() {
        val paragraph = parseMarkdown("**Best overall**", codeBg, link).single() as MdBlock.Paragraph

        assertEquals("Best overall", paragraph.text.text)
        assertTrue(
            paragraph.text.spanStyles.any {
                it.item.fontWeight == FontWeight.Bold && it.end - it.start == "Best overall".length
            },
        )
    }
}

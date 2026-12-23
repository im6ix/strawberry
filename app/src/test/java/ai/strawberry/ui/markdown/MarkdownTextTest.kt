package ai.strawberry.ui.markdown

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

    @Test
    fun `pipe table parses to a table block`() {
        val table = parseMarkdown(
            """
            | Model | Score |
            | --- | --- |
            | GLM-5.3 | 9 |
            | Kimi K3 | 8 |
            """.trimIndent(),
            codeBg,
            link,
        ).single() as MdBlock.Table

        assertEquals(listOf("Model", "Score"), table.headers.map { it.text })
        assertEquals(2, table.rows.size)
        assertEquals(listOf("GLM-5.3", "9"), table.rows[0].map { it.text })
        assertEquals(listOf("Kimi K3", "8"), table.rows[1].map { it.text })
    }

    @Test
    fun `alignment row sets per-column alignment`() {
        val table = parseMarkdown(
            """
            | Left | Right | Center |
            | :--- | ---: | :---: |
            | a | b | c |
            """.trimIndent(),
            codeBg,
            link,
        ).single() as MdBlock.Table

        assertEquals(
            listOf(TableAlign.Left, TableAlign.Right, TableAlign.Center),
            table.alignments,
        )
    }

    @Test
    fun `table stops at a plain line and the rest stays a paragraph`() {
        val blocks = parseMarkdown(
            """
            | A | B |
            | --- | --- |
            | 1 | 2 |
            Sums up the comparison.
            """.trimIndent(),
            codeBg,
            link,
        )

        assertEquals(2, blocks.size)
        val table = blocks[0] as MdBlock.Table
        assertEquals(1, table.rows.size)
        assertEquals("Sums up the comparison.", (blocks[1] as MdBlock.Paragraph).text.text)
    }

    @Test
    fun `pipe line without a delimiter row stays a paragraph`() {
        val paragraph = parseMarkdown("a | b | c", codeBg, link).single() as MdBlock.Paragraph

        assertEquals("a | b | c", paragraph.text.text)
    }

    @Test
    fun `table cells carry inline styles and links`() {
        val table = parseMarkdown(
            """
            | Source | Verdict |
            | --- | --- |
            | **Best** | [review](https://example.com/r) |
            """.trimIndent(),
            codeBg,
            link,
        ).single() as MdBlock.Table

        val cell = table.rows[0][1]
        assertEquals("review", cell.text)
        assertTrue(cell.getLinkAnnotations(0, cell.length).isNotEmpty())
        assertTrue(table.rows[0][0].spanStyles.any { it.item.fontWeight == FontWeight.Bold })
    }

    @Test
    fun `ragged table rows are padded and clamped to the header`() {
        val table = parseMarkdown(
            """
            | A | B | C |
            | --- | --- | --- |
            | one |
            | x | y | z | extra |
            """.trimIndent(),
            codeBg,
            link,
        ).single() as MdBlock.Table

        assertEquals(2, table.rows.size)
        assertEquals(listOf("one", "", ""), table.rows[0].map { it.text })
        assertEquals(listOf("x", "y", "z"), table.rows[1].map { it.text })
    }
}

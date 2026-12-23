package ai.strawberry.ui.markdown

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withLink

sealed interface MdBlock {
    data class Paragraph(val text: AnnotatedString) : MdBlock
    data class Heading(val level: Int, val text: AnnotatedString) : MdBlock
    data class Bullet(val level: Int, val marker: String, val text: AnnotatedString) : MdBlock
    data class Numbered(val level: Int, val index: Int, val text: AnnotatedString) : MdBlock
    data class Quote(val text: AnnotatedString) : MdBlock
    data class Code(val language: String?, val code: String) : MdBlock
    data class Table(
        val headers: List<AnnotatedString>,
        val alignments: List<TableAlign?>,
        val rows: List<List<AnnotatedString>>,
    ) : MdBlock
    data object Rule : MdBlock
}

enum class TableAlign { Left, Center, Right }

private val HEADING = Regex("""^[ \t]{0,3}(#{1,6})[ \t]+(.*?)(?:[ \t]+#+)?[ \t]*$""")
private val BULLET = Regex("""^([ \t]*)([-*+•])[ \t]+(.*)$""")
private val NUMBERED = Regex("""^([ \t]*)(\d{1,9})[.)][ \t]+(.*)$""")
private val QUOTE = Regex("""^[ \t]{0,3}>[ \t]?(.*)$""")
private val RULE = Regex("""^[ \t]{0,3}([-*_])[ \t]*(?:\1[ \t]*){2,}$""")

/** A fenced code marker: the fence may be indented under a list item. */
private data class FenceMarker(
    val indent: Int,
    val char: Char,
    val length: Int,
    val language: String?,
)

private fun fenceOpen(line: String): FenceMarker? {
    val indent = line.indexOfFirst { it != ' ' && it != '\t' }
    if (indent < 0) return null
    val char = line[indent]
    if (char != '`' && char != '~') return null
    var end = indent
    while (end < line.length && line[end] == char) end++
    val length = end - indent
    if (length < 3) return null
    val info = line.substring(end).trim()
    if (char == '`' && info.contains('`')) return null
    return FenceMarker(indent, char, length, info.ifBlank { null })
}

/** A closing fence is marker-only, the same character, and at least as long. */
private fun fenceCloses(line: String, marker: FenceMarker): Boolean {
    val start = line.indexOfFirst { it != ' ' && it != '\t' }
    if (start < 0 || line[start] != marker.char) return false
    var end = start
    while (end < line.length && line[end] == marker.char) end++
    return end - start >= marker.length && line.substring(end).isBlank()
}

private fun stripIndent(line: String, width: Int): String {
    var end = 0
    while (end < line.length && end < width && (line[end] == ' ' || line[end] == '\t')) end++
    return line.substring(end)
}

/**
 * Inline markup ordered so that code spans win over everything else and links
 * are consumed before bold/italic markers. Group numbers are used below.
 */
private val INLINE = Regex(
    "`([^`\\n]+)`" +
        "|\\[([^\\]]+)\\]\\(((?:[^()\\s]|\\([^()\\s]*\\))+)\\)" +
        "|\\*\\*\\*(.+?)\\*\\*\\*" +
        "|___(.+?)___" +
        "|\\*\\*(.+?)\\*\\*" +
        "|__(.+?)__" +
        "|~~(.+?)~~" +
        "|==(.+?)==" +
        "|\\*([^\\s*](?:[^*\\n]*[^\\s*])?)\\*" +
        "|(?<![\\w_])_([^\\s_](?:[^_\\n]*[^\\s_])?)_(?![\\w_])" +
        "|<((?:https?://|mailto:)[^>\\s]+)>"
)

private fun levelFor(indent: Int): Int = (indent / 2).coerceIn(0, 6)

private fun isBlockStart(line: String): Boolean =
    line.isBlank() ||
        fenceOpen(line) != null ||
        HEADING.matchEntire(line) != null ||
        RULE.matchEntire(line) != null ||
        QUOTE.matchEntire(line) != null ||
        BULLET.matchEntire(line) != null ||
        NUMBERED.matchEntire(line) != null

/** Only an ordered marker of one may interrupt an existing paragraph. */
private fun isParagraphBreak(line: String): Boolean {
    if (!isBlockStart(line)) return false
    val numbered = NUMBERED.matchEntire(line) ?: return true
    return numbered.groupValues[2].toIntOrNull() == 1
}

/**
 * A GFM table row split into cells: optional edge pipes, cells separated by `|`.
 */
private fun splitRow(line: String): List<String> = line.trim().trim('|').split('|').map { it.trim() }

/**
 * A GFM delimiter row (`| --- | :---: | ---: |`) mapped to per-column alignment.
 * Null when the line is not a delimiter row. Single-column shapes are rejected so
 * ordinary piped prose never turns into a table.
 */
private fun delimiterRow(line: String?): List<TableAlign?>? {
    if (line == null || !line.contains('|')) return null
    val cells = splitRow(line)
    if (cells.size < 2) return null
    return cells.map { cell ->
        val t = cell.trim()
        if (!Regex(":?-{3,}:?").matches(t)) return null
        when {
            t.startsWith(":") && t.endsWith(":") -> TableAlign.Center
            t.endsWith(":") -> TableAlign.Right
            t.startsWith(":") -> TableAlign.Left
            else -> null
        }
    }
}

/**
 * Consumes a table: header line, delimiter line, then body rows while they carry pipes.
 * Ragged rows are padded and clamped to the header's width.
 */
private fun parseTable(
    lines: List<String>,
    start: Int,
    out: MutableList<MdBlock>,
    codeBg: Color,
    link: Color,
): Int {
    val width = delimiterRow(lines[start + 1])!!.size
    val alignments = delimiterRow(lines[start + 1])!!
    val headers = List(width) { idx -> annotate(splitRow(lines[start]).getOrElse(idx) { "" }, codeBg, link) }
    val rows = ArrayList<List<AnnotatedString>>()
    var i = start + 2
    while (i < lines.size) {
        val line = lines[i]
        if (line.isBlank() || !line.contains('|') || isBlockStart(line)) break
        rows += List(width) { idx -> annotate(splitRow(line).getOrElse(idx) { "" }, codeBg, link) }
        i++
    }
    out.add(MdBlock.Table(headers, alignments, rows))
    return i
}

/**
 * Parses the Markdown flavours models actually emit. The parser is deliberately
 * line based: a heading is always one block, lists stop when a non-list line
 * appears, and fenced code is copied verbatim. Previously headings swallowed
 * the paragraph after them and lists only worked when preceded by a blank line.
 */
internal fun parseMarkdown(text: String, codeBg: Color, link: Color): List<MdBlock> {
    val lines = text.replace("\r\n", "\n").replace('\r', '\n').lines()
    val out = ArrayList<MdBlock>()
    var i = 0

    while (i < lines.size) {
        val line = lines[i]

        if (line.isBlank()) {
            i++
            continue
        }

        val fence = fenceOpen(line)
        if (fence != null) {
            val code = ArrayList<String>()
            i++
            while (i < lines.size) {
                if (fenceCloses(lines[i], fence)) {
                    i++
                    break
                }
                code.add(stripIndent(lines[i], fence.indent))
                i++
            }
            out.add(MdBlock.Code(fence.language, code.joinToString("\n")))
            continue
        }

        val heading = HEADING.matchEntire(line)
        if (heading != null) {
            out.add(
                MdBlock.Heading(
                    level = heading.groupValues[1].length,
                    text = annotate(heading.groupValues[2].trim(), codeBg, link),
                )
            )
            i++
            continue
        }

        if (RULE.matches(line)) {
            out.add(MdBlock.Rule)
            i++
            continue
        }

        if (QUOTE.matchEntire(line) != null) {
            val quoted = ArrayList<String>()
            while (i < lines.size) {
                val candidate = lines[i]
                val match = QUOTE.matchEntire(candidate)
                if (match != null) {
                    quoted.add(match.groupValues[1].trimEnd())
                    i++
                    continue
                }
                if (candidate.isBlank() || isParagraphBreak(candidate)) break
                quoted.add(candidate.trim())
                i++
            }
            out.add(MdBlock.Quote(annotate(quoted.joinToString("\n"), codeBg, link)))
            continue
        }

        if (BULLET.matchEntire(line) != null || NUMBERED.matchEntire(line) != null) {
            i = parseList(lines, i, out, codeBg, link)
            continue
        }

        if (line.contains('|') && delimiterRow(lines.getOrNull(i + 1)) != null) {
            i = parseTable(lines, i, out, codeBg, link)
            continue
        }

        val paragraph = ArrayList<String>()
        while (i < lines.size) {
            val candidate = lines[i]
            if (isParagraphBreak(candidate)) break
            paragraph.add(candidate.trim())
            i++
        }
        if (paragraph.isNotEmpty()) {
            out.add(MdBlock.Paragraph(annotate(paragraph.joinToString("\n"), codeBg, link)))
        }
    }

    return out
}

private data class RawListItem(
    val level: Int,
    val marker: String?,
    val number: Int?,
    val body: StringBuilder,
)

private fun parseList(
    lines: List<String>,
    start: Int,
    out: MutableList<MdBlock>,
    codeBg: Color,
    link: Color,
): Int {
    val items = ArrayList<RawListItem>()
    var i = start

    while (i < lines.size) {
        val line = lines[i]

        if (line.isBlank()) {
            val next = lines.getOrNull(i + 1)
            if (next != null && (BULLET.matchEntire(next) != null || NUMBERED.matchEntire(next) != null)) {
                i++
                continue
            }
            break
        }

        val bullet = BULLET.matchEntire(line)
        val numbered = NUMBERED.matchEntire(line)
        if (bullet != null) {
            val level = levelFor(bullet.groupValues[1].length)
            val body = bullet.groupValues[3].trim()
            items.add(RawListItem(level, bullet.groupValues[2], null, StringBuilder(body)))
            i++
            continue
        }
        if (numbered != null) {
            val level = levelFor(numbered.groupValues[1].length)
            val body = numbered.groupValues[3].trim()
            val number = numbered.groupValues[2].toIntOrNull() ?: 1
            items.add(RawListItem(level, null, number, StringBuilder(body)))
            i++
            continue
        }

        val last = items.lastOrNull()
        if (last != null && !isBlockStart(line)) {
            last.body.append('\n').append(line.trim())
            i++
            continue
        }
        break
    }

    val counters = HashMap<Int, Int>()
    items.forEach { item ->
        counters.keys.removeAll { it > item.level }
        val body = annotate(item.body.toString(), codeBg, link)
        val number = item.number
        if (number != null) {
            val index = (counters[item.level] ?: (number - 1)) + 1
            counters[item.level] = index
            out.add(MdBlock.Numbered(item.level, index, body))
        } else {
            counters.keys.removeAll { it >= item.level }
            out.add(MdBlock.Bullet(item.level, item.marker ?: "•", body))
        }
    }
    return i
}

private fun annotate(text: String, codeBg: Color, link: Color): AnnotatedString = buildAnnotatedString {
    var cursor = 0
    for (match in INLINE.findAll(text)) {
        if (match.range.first < cursor) continue
        if (match.range.first > cursor) append(text, cursor, match.range.first)

        val groups = match.groupValues
        when {
            groups[1].isNotEmpty() ->
                appendStyled(groups[1], SpanStyle(fontFamily = FontFamily.Monospace, background = codeBg))
            groups[2].isNotEmpty() -> appendLink(groups[2], groups[3], link)
            groups[4].isNotEmpty() || groups[5].isNotEmpty() -> appendStyled(
                groups[4].ifEmpty { groups[5] },
                SpanStyle(fontWeight = FontWeight.Bold, fontStyle = FontStyle.Italic),
            )
            groups[6].isNotEmpty() || groups[7].isNotEmpty() ->
                appendStyled(groups[6].ifEmpty { groups[7] }, SpanStyle(fontWeight = FontWeight.Bold))
            groups[8].isNotEmpty() ->
                appendStyled(groups[8], SpanStyle(textDecoration = TextDecoration.LineThrough))
            groups[9].isNotEmpty() ->
                appendStyled(groups[9], SpanStyle(background = link.copy(alpha = 0.18f)))
            groups[10].isNotEmpty() || groups[11].isNotEmpty() ->
                appendStyled(groups[10].ifEmpty { groups[11] }, SpanStyle(fontStyle = FontStyle.Italic))
            groups[12].isNotEmpty() -> appendLink(groups[12], groups[12], link)
        }
        cursor = match.range.last + 1
    }
    if (cursor < text.length) append(text, cursor, text.length)
}

private fun AnnotatedString.Builder.appendStyled(text: String, style: SpanStyle) {
    val start = length
    append(text)
    addStyle(style, start, length)
}

private fun AnnotatedString.Builder.appendLink(text: String, url: String, color: Color) {
    withLink(
        LinkAnnotation.Url(
            url,
            TextLinkStyles(
                style = SpanStyle(color = color, textDecoration = TextDecoration.Underline),
            )
        )
    ) {
        append(text)
    }
}

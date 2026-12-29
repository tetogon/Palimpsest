package app.palimpsest.ui

import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.InlineTextContent
import androidx.compose.foundation.text.appendInlineContent
import androidx.compose.material3.Checkbox
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withLink
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import app.palimpsest.ui.ThemeCss.Part

enum class MdAlign { START, CENTER, END }

enum class MdSize(val fraction: Float) { S(0.38f), M(0.62f), L(1f) }

/** Block-level Markdown, the subset the editor's toolbar produces. */
sealed interface MdBlock {
    data class Heading(val level: Int, val text: String, val align: MdAlign = MdAlign.START) : MdBlock
    /** [indent]: levels moved in (two spaces each in the source). */
    data class Paragraph(val text: String, val align: MdAlign = MdAlign.START, val indent: Int = 0) : MdBlock
    /** An attachment placed in the text: `![center m](att:<id>)` on its own line. */
    data class Embed(val id: String, val align: MdAlign, val size: MdSize) : MdBlock
    data class Bullet(val indent: Int, val text: String) : MdBlock
    data class Numbered(val indent: Int, val number: String, val text: String) : MdBlock
    /** [line] is the index of the source line, for ticking it in place. */
    data class Task(val indent: Int, val checked: Boolean, val text: String, val line: Int) : MdBlock
    data class Quote(val text: String) : MdBlock
    /** [lang] is the fence's info string (```kotlin), lower case; empty when there is none. */
    data class Code(val text: String, val lang: String = "") : MdBlock
    /** A GitHub table: a header row, a `|---|:-:|` row, then body rows, all with the header's width. */
    data class Table(val header: List<String>, val align: List<MdAlign>, val rows: List<List<String>>) : MdBlock
    /** A formula on its own: `$$…$$` on one line, or between two lines of `$$`. */
    data class Math(val tex: String) : MdBlock
    data object Rule : MdBlock
}

object Md {
    /** `:-: ` centres a paragraph, `--: ` aligns it right (as in Markdown table columns). */
    val ALIGN = Regex("""^(:-:|--:)\s""")
    val EMBED = Regex("""^!\[(left|center|right)?(?:\s+(s|m|l))?]\(att:([0-9a-f]{32})\)\s*$""")
    val HEADING = Regex("""^(#{1,3})\s+(.*)$""")

    fun alignOf(prefix: String?) = when (prefix) {
        ":-:" -> MdAlign.CENTER
        "--:" -> MdAlign.END
        else -> MdAlign.START
    }

    fun embedLine(id: String, align: MdAlign = MdAlign.CENTER, size: MdSize = MdSize.L): String {
        val a = when (align) {
            MdAlign.START -> "left"
            MdAlign.CENTER -> "center"
            MdAlign.END -> "right"
        }
        return "![$a ${size.name.lowercase()}](att:$id)"
    }

    fun parseEmbed(line: String): MdBlock.Embed? = EMBED.matchEntire(line)?.let { m ->
        val align = when (m.groupValues[1]) {
            "left" -> MdAlign.START
            "right" -> MdAlign.END
            else -> MdAlign.CENTER
        }
        val size = when (m.groupValues[2]) {
            "s" -> MdSize.S
            "m" -> MdSize.M
            else -> MdSize.L
        }
        MdBlock.Embed(m.groupValues[3], align, size)
    }

    val TASK = Regex("""^(\s*)[-*+]\s+\[([ xX])](?:\s+(.*))?$""")
    val BULLET = Regex("""^(\s*)([-*+])\s+(.*)$""")
    val NUMBERED = Regex("""^(\s*)(\d{1,9})([.)])\s+(.*)$""")
    val QUOTE = Regex("""^>\s?(.*)$""")
    private val RULE = Regex("""^\s*([-*_])(\s*\1){2,}\s*$""")
    val FENCE = Regex("""^\s*```""")
    private val FENCE_LANG = Regex("""^\s*```\s*([\w+#.-]*)""")
    private val TABLE_DELIMITER = Regex("""^\s*\|?\s*:?-+:?\s*(\|\s*:?-+:?\s*)*\|?\s*$""")

    /** Cells of a table row: split on `|` that is not escaped, outer pipes optional. */
    fun tableCells(line: String): List<String> {
        var t = line.trim()
        if (t.startsWith("|")) t = t.substring(1)
        if (t.endsWith("|") && !t.endsWith("\\|")) t = t.dropLast(1)
        return t.split(Regex("""(?<!\\)\|""")).map { it.trim().replace("\\|", "|") }
    }

    /** The table starting at [lines][at], or null; the second value is the line after it. */
    fun table(lines: List<String>, at: Int): Pair<MdBlock.Table, Int>? {
        if (at + 1 >= lines.size || '|' !in lines[at] || '|' !in lines[at + 1]) return null
        if (!TABLE_DELIMITER.matches(lines[at + 1])) return null
        val header = tableCells(lines[at])
        val delimiter = tableCells(lines[at + 1])
        if (header.size != delimiter.size) return null
        val align = delimiter.map {
            when {
                it.startsWith(":") && it.endsWith(":") -> MdAlign.CENTER
                it.endsWith(":") -> MdAlign.END
                else -> MdAlign.START
            }
        }
        val rows = mutableListOf<List<String>>()
        var i = at + 2
        while (i < lines.size && lines[i].isNotBlank() && '|' in lines[i]) {
            val cells = tableCells(lines[i])
            rows += List(header.size) { cells.getOrElse(it) { "" } }
            i++
        }
        return MdBlock.Table(header, align, rows) to i
    }

    /**
     * Inline tokens, earliest match wins: code, bold, strike, italic, link, bare URL, formula.
     * A formula `$…$` follows pandoc: no space inside either dollar and no digit right after the
     * closing one, so "$5 and $10" stays text.
     */
    val INLINE = Regex(
        """`([^`\n]+)`""" +
            """|\*\*(.+?)\*\*""" +
            """|__(.+?)__""" +
            """|~~(.+?)~~""" +
            """|\*(?![\s*])(.+?)(?<![\s*])\*""" +
            """|(?<![\p{L}\p{N}_])_(?![\s_])(.+?)(?<![\s_])_(?![\p{L}\p{N}_])""" +
            """|\[([^\]\n]+)]\(([^)\s]+)\)""" +
            """|(https?://[^\s<>()]+[^\s<>().,;:!?'"])""" +
            """|(?<![\\$\p{L}\p{N}])\$(?![\s$])([^$\n]+?)(?<![\s\\])\$(?![\p{N}$])""",
    )
    val DISPLAY_MATH = Regex("""^\s*\$\$(.+)\$\$\s*$""")
    val MATH_FENCE = Regex("""^\s*\$\$\s*$""")

    fun parse(body: String): List<MdBlock> = parseLines(body).first

    /** The blocks of [body], and for each the index of the source line it starts on. */
    fun parseLines(body: String): Pair<List<MdBlock>, List<Int>> {
        val lines = body.split('\n')
        val out = mutableListOf<MdBlock>()
        val starts = mutableListOf<Int>()
        val para = StringBuilder()
        var paraAlign = MdAlign.START
        var paraIndent = 0
        var paraStart = 0
        var at = 0
        fun add(b: MdBlock) {
            out += b
            starts += at
        }
        fun flush() {
            if (para.isNotEmpty()) {
                out += MdBlock.Paragraph(para.toString(), paraAlign, paraIndent)
                starts += paraStart
            }
            para.clear()
            paraAlign = MdAlign.START
            paraIndent = 0
        }
        /** Starts a paragraph, or continues the one going on. */
        fun paragraph(text: String, align: MdAlign, indent: Int) {
            if (para.isNotEmpty() && (paraAlign != align || paraIndent != indent)) flush()
            if (para.isEmpty()) paraStart = at else para.append('\n')
            para.append(text)
            paraAlign = align
            paraIndent = indent
        }
        var i = 0
        while (i < lines.size) {
            val line = lines[i]
            at = i
            if (FENCE.containsMatchIn(line)) {
                flush()
                val lang = FENCE_LANG.find(line)?.groupValues?.get(1).orEmpty().lowercase()
                val code = StringBuilder()
                i++
                while (i < lines.size && !FENCE.containsMatchIn(lines[i])) {
                    if (code.isNotEmpty()) code.append('\n')
                    code.append(lines[i])
                    i++
                }
                add(MdBlock.Code(code.toString(), lang))
                i++
                continue
            }
            val table = table(lines, i)
            if (table != null) {
                flush()
                add(table.first)
                i = table.second
                continue
            }
            val display = DISPLAY_MATH.matchEntire(line)
            if (display != null) {
                flush()
                add(MdBlock.Math(display.groupValues[1].trim()))
                i++
                continue
            }
            if (MATH_FENCE.matches(line)) {
                val close = (i + 1 until lines.size).firstOrNull { MATH_FENCE.matches(lines[it]) }
                if (close != null) {
                    flush()
                    add(MdBlock.Math(lines.subList(i + 1, close).joinToString("\n").trim()))
                    i = close + 1
                    continue
                }
            }
            val embed = parseEmbed(line)
            if (embed != null) {
                flush()
                add(embed)
                i++
                continue
            }
            val alignMatch = ALIGN.find(line)
            val align = alignOf(alignMatch?.groupValues?.get(1))
            val text = if (alignMatch != null) line.substring(alignMatch.range.last + 1) else line
            val heading = HEADING.matchEntire(text)
            if (heading != null) {
                flush()
                add(MdBlock.Heading(heading.groupValues[1].length, heading.groupValues[2], align))
                i++
                continue
            }
            if (alignMatch != null && text.isNotBlank()) {
                paragraph(text, align, 0)
                i++
                continue
            }
            val task = TASK.matchEntire(line)
            val bullet = BULLET.matchEntire(line)
            val numbered = NUMBERED.matchEntire(line)
            val quote = QUOTE.matchEntire(line)
            when {
                line.isBlank() -> flush()
                RULE.matches(line) -> { flush(); add(MdBlock.Rule) }
                task != null -> {
                    flush()
                    add(MdBlock.Task(task.groupValues[1].length / 2, task.groupValues[2] != " ", task.groupValues[3], i))
                }
                bullet != null -> { flush(); add(MdBlock.Bullet(bullet.groupValues[1].length / 2, bullet.groupValues[3])) }
                numbered != null -> {
                    flush()
                    add(MdBlock.Numbered(numbered.groupValues[1].length / 2, numbered.groupValues[2], numbered.groupValues[4]))
                }
                quote != null -> {
                    flush()
                    val last = out.lastOrNull()
                    if (last is MdBlock.Quote) out[out.lastIndex] = MdBlock.Quote(last.text + "\n" + quote.groupValues[1])
                    else add(MdBlock.Quote(quote.groupValues[1]))
                }
                else -> {
                    // Lines moved in with spaces (two a level, a tab as one) are indented paragraphs.
                    val lead = line.takeWhile { it == ' ' || it == '\t' }
                    val indent = (lead.count { it == ' ' } + 2 * lead.count { it == '\t' }) / 2
                    paragraph(if (indent > 0) line.trimStart() else line, MdAlign.START, indent)
                }
            }
            i++
        }
        flush()
        return out to starts
    }

    /** Ticks or unticks the task on source line [line]. */
    fun toggleTask(body: String, line: Int): String {
        val lines = body.split('\n').toMutableList()
        if (line !in lines.indices || TASK.matchEntire(lines[line]) == null) return body
        val box = Regex("""\[([ xX])]""").find(lines[line]) ?: return body
        lines[line] = lines[line].replaceRange(box.range, if (box.groupValues[1] == " ") "[x]" else "[ ]")
        return lines.joinToString("\n")
    }

    fun wordCount(text: String) = Regex("""[\p{L}\p{N}]+""").findAll(text).count()

    /** Words of a search query to find inside an entry; `#tag` tokens are left out. */
    fun findTerms(query: String): List<String> =
        query.split(' ').filter { it.isNotBlank() && !it.startsWith("#") }.map(::fold).distinct()

    /** Case and ё/е do not matter; the length stays the same, so ranges map back. */
    private fun fold(s: String) = buildString(s.length) { for (c in s) append(if (c == 'ё' || c == 'Ё') 'е' else c.lowercaseChar()) }

    /** Ranges of [text] matching any of [terms], sorted and merged. */
    fun findRanges(text: String, terms: List<String>): List<IntRange> {
        if (terms.isEmpty() || text.isEmpty()) return emptyList()
        val folded = fold(text)
        val hits = mutableListOf<IntRange>()
        for (term in terms) {
            var at = folded.indexOf(term)
            while (at >= 0) {
                hits += at until at + term.length
                at = folded.indexOf(term, at + 1)
            }
        }
        hits.sortBy { it.first }
        val merged = mutableListOf<IntRange>()
        for (h in hits) {
            val last = merged.lastOrNull()
            if (last != null && h.first <= last.last + 1) merged[merged.lastIndex] = last.first..maxOf(last.last, h.last) else merged += h
        }
        return merged
    }

    fun countMatches(text: String, terms: List<String>) = findRanges(text, terms).size
}

/** Search in an entry: everything but the matches fades (spec: no highlight colour). */
fun AnnotatedString.dimmed(terms: List<String>, dim: Color): AnnotatedString {
    if (terms.isEmpty()) return this
    val hits = Md.findRanges(text, terms)
    val base = this
    return buildAnnotatedString {
        append(base)
        var at = 0
        for (r in hits) {
            if (r.first > at) addStyle(SpanStyle(color = dim), at, r.first)
            at = r.last + 1
        }
        if (at < length) addStyle(SpanStyle(color = dim), at, length)
    }
}

/** [find] and [dim]: a link without a match fades like the text around it. */
private class InlineColors(
    val link: Color,
    val codeBackground: Color,
    val find: List<String> = emptyList(),
    val dim: Color = link,
    val code: Color = Color.Unspecified,
    val strong: Color = Color.Unspecified,
    val em: Color = Color.Unspecified,
    val underline: Boolean = true,
)

/**
 * [links] false: link text and bare URLs come out as plain text, nothing to tap. With [math], a
 * formula that draws becomes inline content (see [MathRenderer.inlineContent]); otherwise it
 * shows as monospace TeX.
 */
private fun inline(
    text: String,
    colors: InlineColors,
    onLink: (String) -> Unit,
    links: Boolean = true,
    math: MathRenderer? = null,
): AnnotatedString = buildAnnotatedString {
    val mono = SpanStyle(color = colors.code, fontFamily = FontFamily.Monospace, background = colors.codeBackground, fontSize = 0.9.em)
    val bold = SpanStyle(color = colors.strong, fontWeight = FontWeight.Bold)
    val italic = SpanStyle(color = colors.em, fontStyle = FontStyle.Italic)
    fun walk(s: String) {
        var at = 0
        for (m in Md.INLINE.findAll(s)) {
            append(s.substring(at, m.range.first))
            val g = m.groupValues
            when {
                g[1].isNotEmpty() -> withStyle(mono) { append(g[1]) }
                g[2].isNotEmpty() -> withStyle(bold) { walk(g[2]) }
                g[3].isNotEmpty() -> withStyle(bold) { walk(g[3]) }
                g[4].isNotEmpty() -> withStyle(SpanStyle(textDecoration = TextDecoration.LineThrough)) { walk(g[4]) }
                g[5].isNotEmpty() -> withStyle(italic) { walk(g[5]) }
                g[6].isNotEmpty() -> withStyle(italic) { walk(g[6]) }
                g[7].isNotEmpty() -> if (links) link(g[8], g[7], colors, onLink) { walk(g[7]) } else walk(g[7])
                g[9].isNotEmpty() -> if (links) link(g[9], g[9], colors, onLink) { append(g[9]) } else append(g[9])
                g[10].isNotEmpty() ->
                    if (math?.render(g[10], display = false) != null) appendInlineContent(MathRenderer.inlineId(g[10]), g[10])
                    else withStyle(mono) { append(g[10]) }
            }
            at = m.range.last + 1
        }
        append(s.substring(at))
    }

    walk(text)
}

/**
 * Lines of a preview, a `$$` block folded into one line, with whether that line is such a
 * block formula. A `$$` the preview cut off before its closing one is dropped.
 */
private fun previewLines(preview: String): List<Pair<String, Boolean>> {
    val lines = preview.lines()
    val out = mutableListOf<Pair<String, Boolean>>()
    var i = 0
    while (i < lines.size) {
        val line = lines[i]
        val display = Md.DISPLAY_MATH.matchEntire(line)
        if (display != null) {
            out += display.groupValues[1].trim() to true
        } else if (Md.MATH_FENCE.matches(line)) {
            val close = (i + 1 until lines.size).firstOrNull { Md.MATH_FENCE.matches(lines[it]) }
            if (close != null) {
                out += lines.subList(i + 1, close).joinToString(" ").trim() to true
                i = close
            }
        } else {
            out += line to false
        }
        i++
    }
    return out
}

/** Every formula of a preview, inline and block, for [MathRenderer.inlineContent]. */
fun previewFormulas(preview: String): List<String> = previewLines(preview).flatMap { (line, display) ->
    if (display) listOf(line) else Md.INLINE.findAll(line).mapNotNull { it.groups[10]?.value }.toList()
}

/**
 * A list preview from the core, which keeps `#` headings and inline markers: drawn bold,
 * italic and so on like read mode, with headings in bold. Links are plain text here, so a tap
 * opens the card. With [math], formulas are drawn too, a block one at the height of a line;
 * without it they stay TeX in monospace.
 */
fun previewText(preview: String, codeBackground: Color = Color.Unspecified, math: MathRenderer? = null): AnnotatedString = buildAnnotatedString {
    val colors = InlineColors(Color.Unspecified, codeBackground)
    previewLines(preview).forEachIndexed { i, (line, display) ->
        if (i > 0) append('\n')
        val heading = Md.HEADING.matchEntire(line)
        if (display) {
            if (math?.render(line, display = false) != null) appendInlineContent(MathRenderer.inlineId(line), line)
            else withStyle(SpanStyle(fontFamily = FontFamily.Monospace, background = codeBackground, fontSize = 0.9.em)) { append(line) }
        } else if (heading != null) {
            withStyle(SpanStyle(fontWeight = FontWeight.Bold)) { append(inline(heading.groupValues[2], colors, {}, links = false, math = math)) }
        } else {
            append(inline(line, colors, {}, links = false, math = math))
        }
    }
}

/** [previewText] without the styles: for titles, labels and sorting. */
fun previewPlain(preview: String): String = previewText(preview).text

/** Links never open directly: [onLink] asks first. */
private fun AnnotatedString.Builder.link(
    url: String,
    label: String,
    colors: InlineColors,
    onLink: (String) -> Unit,
    content: AnnotatedString.Builder.() -> Unit,
) {
    val faded = colors.find.isNotEmpty() && Md.findRanges(label, colors.find).isEmpty()
    val annotation = LinkAnnotation.Clickable(
        tag = url,
        styles = TextLinkStyles(SpanStyle(color = if (faded) colors.dim else colors.link, textDecoration = if (colors.underline) TextDecoration.Underline else TextDecoration.None)),
        linkInteractionListener = { onLink(url) },
    )
    withLink(annotation) { content() }
}

/**
 * Read mode. Deliberately not selectable: copying from here would bypass the clipboard guard;
 * switch to editing to copy.
 */
@Composable
fun MarkdownText(
    body: String,
    onToggleTask: (Int) -> Unit,
    onLink: (String) -> Unit,
    modifier: Modifier = Modifier,
    find: List<String> = emptyList(),
    /** A tap or a long press on a block, with the source line it starts on: to edit there. */
    onPress: ((line: Int) -> Unit)? = null,
) {
    val parsed = remember(body) { Md.parseLines(body) }
    val blocks = parsed.first
    val scheme = MaterialTheme.colorScheme
    val theme = look
    val body1 = reading.copy(color = scheme.onSurface)
    val code = theme[Part.CODE]
    val codeBackground = code.background ?: scheme.surfaceContainerHighest
    val codeText = code.text(scheme.onSurface) ?: scheme.onSurface
    val quote = theme[Part.QUOTE]
    val dim = scheme.onSurface.copy(alpha = 0.32f)
    val colors = remember(scheme, theme, find, dim) {
        InlineColors(
            theme[Part.LINK].color ?: scheme.primary, codeBackground, find, dim,
            // Without a theme the code keeps the colour of the text around it (a done task, a quote).
            code = if (code.color == null && code.background == null) Color.Unspecified else codeText,
            strong = theme[Part.STRONG].color ?: Color.Unspecified,
            em = theme[Part.EM].color ?: Color.Unspecified,
            underline = theme[Part.LINK].underline ?: true,
        )
    }
    val textPx = with(LocalDensity.current) { body1.fontSize.toPx() }
    val math = remember(textPx, scheme.onSurface) { MathRenderer(textPx, scheme.onSurface.toArgb()) }
    val codeColors = remember(scheme) { CodeColors(scheme.primary, scheme.tertiary, scheme.secondary, scheme.outline) }
    fun inl(t: String) = inline(t, colors, onLink, math = math).dimmed(find, dim)
    fun tex(t: String) = math.inlineContent(t)

    @Composable
    fun heading(block: MdBlock.Heading, m: Modifier = Modifier) = FindText(
        inl(block.text), find,
        inlineContent = tex(block.text),
        style = when (block.level) {
            1 -> theme[Part.H1].on(MaterialTheme.typography.headlineMedium)
            2 -> theme[Part.H2].on(MaterialTheme.typography.headlineSmall)
            else -> theme[Part.H3].on(MaterialTheme.typography.titleLarge.copy(fontFamily = theme.headingFont))
        },
        textAlign = block.align.textAlign(),
        modifier = m.padding(top = 6.dp),
    )

    @Composable
    fun paragraph(block: MdBlock.Paragraph, m: Modifier = Modifier) = FindText(
        inl(block.text), find, style = body1, textAlign = block.align.textAlign(),
        modifier = m.padding(start = (block.indent * 20).dp), inlineContent = tex(block.text),
    )

    Column(modifier, verticalArrangement = Arrangement.spacedBy(10.dp)) {
        for ((index, block) in blocks.withIndex()) {
            val line = parsed.second[index]
            // Links and check boxes take their own taps first.
            val press = if (onPress != null) {
                Modifier.fillMaxWidth().pointerInput(line, onPress) {
                    detectTapGestures(onTap = { onPress(line) }, onLongPress = { onPress(line) })
                }
            } else Modifier
            Box(press) { when (block) {
                is MdBlock.Embed -> Unit // photos are blocks of their own (see Doc)
                is MdBlock.Heading -> heading(block, Modifier.fillMaxWidth())
                is MdBlock.Paragraph -> paragraph(block, Modifier.fillMaxWidth())
                is MdBlock.Bullet -> ListRow(block.indent, "•", inl(block.text), body1, find, tex(block.text))
                is MdBlock.Numbered -> ListRow(block.indent, "${block.number}.", inl(block.text), body1, find, tex(block.text))
                is MdBlock.Task -> Row(Modifier.padding(start = (block.indent * 20).dp), verticalAlignment = Alignment.Top) {
                    Checkbox(checked = block.checked, onCheckedChange = { onToggleTask(block.line) }, modifier = Modifier.size(36.dp))
                    Spacer(Modifier.width(6.dp))
                    FindText(
                        inl(block.text), find,
                        style = body1.copy(
                            color = if (block.checked) scheme.outline else scheme.onSurface,
                            textDecoration = if (block.checked) TextDecoration.LineThrough else null,
                        ),
                        modifier = Modifier.padding(top = 4.dp),
                        inlineContent = tex(block.text),
                    )
                }
                is MdBlock.Quote -> Row(Modifier.height(IntrinsicSize.Min)) {
                    Box(Modifier.width((quote.borderWidth ?: 3f).dp).fillMaxHeight().background(quote.border ?: scheme.primary, RoundedCornerShape(2.dp)))
                    Spacer(Modifier.width(12.dp))
                    FindText(
                        inl(block.text), find,
                        style = quote.on(body1.copy(fontStyle = FontStyle.Italic, color = scheme.onSurfaceVariant)),
                        inlineContent = tex(block.text),
                    )
                }
                is MdBlock.Math -> {
                    val d = math.render(block.tex, display = true)
                    if (d != null) {
                        MathBlock(d, Modifier.padding(vertical = 4.dp))
                    } else {
                        FindText(
                            AnnotatedString(block.tex).dimmed(find, dim), find,
                            style = TextStyle(fontFamily = FontFamily.Monospace, fontSize = 14.sp, color = scheme.error),
                            modifier = Modifier.fillMaxWidth(),
                            textAlign = TextAlign.Center,
                        )
                    }
                }
                is MdBlock.Table -> Box(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())) {
                    TableGrid(block, scheme.outlineVariant, scheme.surfaceContainerHighest) { text, header, align ->
                        FindText(
                            inl(text), find,
                            style = if (header) body1.copy(fontWeight = FontWeight.Bold) else body1,
                            textAlign = align.textAlign(),
                            inlineContent = tex(text),
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
                is MdBlock.Code -> Surface(
                    shape = code.shape(12.dp),
                    color = codeBackground,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    FindText(
                        highlight(block.text, block.lang, codeColors).dimmed(find, dim), find,
                        style = TextStyle(fontFamily = FontFamily.Monospace, fontSize = 14.sp, lineHeight = 20.sp, color = codeText),
                        modifier = Modifier.horizontalScroll(rememberScrollState()).padding(12.dp),
                        softWrap = false,
                    )
                }
                MdBlock.Rule -> HorizontalDivider(Modifier.padding(vertical = 6.dp))
            } }
        }
    }
}

/**
 * A table at its natural width: every column as wide as its widest cell (a long cell wraps at
 * [CELL_MAX]), every row as tall as its tallest. Wider than the screen, it scrolls sideways.
 */
@Composable
private fun TableGrid(
    table: MdBlock.Table,
    line: Color,
    headerBackground: Color,
    cell: @Composable (text: String, header: Boolean, align: MdAlign) -> Unit,
) {
    val rows = listOf(table.header) + table.rows
    val shape = rounded(8.dp)
    Layout(
        content = {
            rows.forEachIndexed { r, row ->
                row.forEachIndexed { c, text ->
                    Box(
                        Modifier
                            .then(if (r == 0) Modifier.background(headerBackground) else Modifier)
                            .border(0.5.dp, line)
                            .padding(horizontal = 10.dp, vertical = 6.dp),
                    ) { cell(text, r == 0, table.align[c]) }
                }
            }
        },
        modifier = Modifier.clip(shape).border(1.dp, line, shape),
    ) { measurables, _ ->
        val cols = table.header.size
        val cap = CELL_MAX.roundToPx()
        val widths = IntArray(cols)
        measurables.forEachIndexed { i, m -> widths[i % cols] = maxOf(widths[i % cols], minOf(m.maxIntrinsicWidth(Int.MAX_VALUE), cap)) }
        val heights = IntArray(rows.size)
        measurables.forEachIndexed { i, m -> heights[i / cols] = maxOf(heights[i / cols], m.minIntrinsicHeight(widths[i % cols])) }
        val placeables = measurables.mapIndexed { i, m -> m.measure(Constraints.fixed(widths[i % cols], heights[i / cols])) }
        layout(widths.sum(), heights.sum()) {
            var y = 0
            for (r in rows.indices) {
                var x = 0
                for (c in 0 until cols) {
                    placeables[r * cols + c].place(x, y)
                    x += widths[c]
                }
                y += heights[r]
            }
        }
    }
}

private val CELL_MAX = 240.dp

private fun MdAlign.textAlign() = when (this) {
    MdAlign.START -> TextAlign.Start
    MdAlign.CENTER -> TextAlign.Center
    MdAlign.END -> TextAlign.End
}

@Composable
private fun ListRow(
    indent: Int,
    marker: String,
    text: AnnotatedString,
    style: TextStyle,
    find: List<String>,
    inlineContent: Map<String, InlineTextContent>,
) {
    Row(Modifier.padding(start = (indent * 20).dp)) {
        Text(marker, style = style.copy(color = MaterialTheme.colorScheme.primary), modifier = Modifier.width(28.dp))
        FindText(text, find, style = style, inlineContent = inlineContent)
    }
}

/** A Text whose search matches can be jumped to (see [FindHits]). */
@Composable
internal fun FindText(
    text: AnnotatedString,
    find: List<String>,
    style: TextStyle,
    modifier: Modifier = Modifier,
    textAlign: TextAlign? = null,
    softWrap: Boolean = true,
    inlineContent: Map<String, InlineTextContent> = emptyMap(),
) {
    val ranges = remember(text, find) { Md.findRanges(text.text, find) }
    val (place, onLayout) = findSource(text.text, ranges)
    Text(
        text, style = style, textAlign = textAlign, softWrap = softWrap, modifier = modifier.then(place),
        onTextLayout = onLayout, inlineContent = inlineContent,
    )
}

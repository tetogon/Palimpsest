package app.palimpsest.ui

import androidx.compose.ui.graphics.Color

/**
 * A theme written by the user in a small part of CSS: variables and a few selectors, each with
 * the properties that make sense for it, `var()` and `@media (prefers-color-scheme: …)`. There
 * is no `url()` and no `@import`: a theme cannot load anything, only name a font added to it. What is not understood is
 * skipped and reported with its line, so a typo never costs the whole theme (docs/themes.md).
 */
object ThemeCss {
    const val MAX_LENGTH = 32 * 1024

    /** More than this helps nobody, and keeps a hostile file from filling the memory. */
    private const val MAX_PROBLEMS = 50

    /** A value after its variables are filled in; also stops `var()` loops and blow-ups. */
    private const val MAX_VALUE = 200

    enum class Reason { SYNTAX, SELECTOR, PROPERTY, VALUE, UNREADABLE, FONT }

    data class Problem(val line: Int, val reason: Reason, val what: String)

    /** What a selector stands for in the app. */
    enum class Part(val selectors: List<String>, val properties: Set<String>) {
        NOTE(listOf(".note"), setOf("color", "background", "font-family", "font-size", "line-height")),
        TITLE(listOf(".title"), HEADING),
        H1(listOf("h1"), HEADING),
        H2(listOf("h2"), HEADING),
        H3(listOf("h3"), HEADING),
        LINK(listOf("a"), setOf("color", "text-decoration")),
        STRONG(listOf("strong", "b"), setOf("color")),
        EM(listOf("em", "i"), setOf("color")),
        CODE(listOf("code", "pre"), setOf("color", "background", "border-radius")),
        QUOTE(listOf("blockquote"), setOf("color", "border", "border-color", "border-width", "font-style")),
        CARD(listOf(".card"), BOX),
        FOLDER(listOf(".folder"), BOX),
        TAG(listOf(".tag"), BOX),
        BUTTON(listOf("button"), BOX),
        INPUT(listOf("input"), BOX),
    }

    /** A font by the name CSS has for it: one of [Stock], or a file the user added. */
    interface Font { val cssName: String }

    /** What every phone carries. */
    enum class Stock(override val cssName: String, private vararg val also: String) : Font {
        SERIF("serif", "noto serif", "georgia", "times new roman"),
        SANS("sans-serif", "sans", "system-ui", "roboto", "arial", "helvetica"),
        MONO("monospace", "mono", "courier new", "consolas"),
        CURSIVE("cursive");

        companion object {
            fun of(name: String): Stock? = name.lowercase().let { n -> entries.firstOrNull { n == it.cssName || n in it.also } }
        }
    }

    data class Style(
        val color: Color? = null,
        val background: Color? = null,
        val border: Color? = null,
        val borderWidth: Float? = null,
        val radius: Float? = null,
        val font: Font? = null,
        val size: Float? = null,
        /** Line height as a multiple of the font size. */
        val line: Float? = null,
        val weight: Int? = null,
        val italic: Boolean? = null,
        val underline: Boolean? = null,
    )

    /**
     * One `name: value`. [dark]: only in that mode, null in both. [part] null: `:root`. It lies
     * at [start] until [end] (past the semicolon), its value from [valueStart] until [valueEnd].
     */
    class Declaration(
        val dark: Boolean?, val part: Part?, val name: String, val value: String, val line: Int,
        val start: Int, val valueStart: Int, val valueEnd: Int, val end: Int, val rule: Rule,
    )

    /** `selectors { … }`, from [start], with its braces at [open] and [close]. */
    class Rule(val dark: Boolean?, val parts: Set<Part?>, val start: Int, val open: Int, val close: Int)

    /** An `@media` for one mode, likewise. */
    class Block(val dark: Boolean, val start: Int, val open: Int, val close: Int)

    /** [code]: the text read, comments blanked out; the places above are places in it. */
    class Sheet(
        val declarations: List<Declaration>, val problems: List<Problem>,
        val rules: List<Rule>, val blocks: List<Block>, val code: String,
        /** Braces never closed, and whether a comment was not. */
        val unclosed: Int, val openComment: Boolean,
    ) {
        /** Whether light and dark differ, by `@media`. */
        val hasModes = blocks.isNotEmpty()
    }

    /** The theme for one mode. [colors]: the known colour variables that are set. */
    class Values(val colors: Map<String, Color>, val radius: Float?, val font: Font?, val problems: List<Problem>)

    /** Colour variables of `:root` the app itself uses. Any other name is the author's own. */
    val COLORS = listOf(
        "--background", "--text", "--muted", "--accent", "--accent-text", "--accent-soft", "--second",
        "--surface", "--surface-high", "--border", "--error",
    )
    const val RADIUS = "--radius"
    const val FONT = "--font"

    /** Plain CSS on `:root` means the matching variable. */
    private val ROOT_ALIASES = mapOf(
        "background" to "--background", "color" to "--text", "accent-color" to "--accent",
        "border-color" to "--border", "border-radius" to RADIUS, "font-family" to FONT,
    )

    // ---- Reading ----------------------------------------------------------------------------

    fun parse(css: String): Sheet = Reader(tidy(css)).read()

    /** The text as [parse] reads it. */
    fun tidy(css: String) = css.replace("\r\n", "\n").take(MAX_LENGTH)

    private class Reader(source: String) {
        private val problems = mutableListOf<Problem>()
        private val out = mutableListOf<Declaration>()
        private val rules = mutableListOf<Rule>()
        private val blocks = mutableListOf<Block>()
        private var unclosed = 0
        private var openComment = false
        private val text = blankComments(source)

        fun read(): Sheet {
            rules(0, text.length, null)
            return Sheet(out, problems, rules, blocks, text, unclosed, openComment)
        }

        private fun problem(at: Int, reason: Reason, what: String) {
            if (problems.size < MAX_PROBLEMS) problems += Problem(lineOf(at, text), reason, short(what))
        }

        private fun lineOf(at: Int, s: String) = 1 + (0 until at.coerceAtMost(s.length)).count { s[it] == '\n' }

        /** Comments become spaces, so every line keeps its number. */
        private fun blankComments(s: String): String {
            val b = StringBuilder(s)
            var at = s.indexOf("/*")
            while (at >= 0) {
                val close = s.indexOf("*/", at + 2)
                val end = if (close < 0) s.length else close + 2
                if (close < 0) {
                    openComment = true
                    problems += Problem(lineOf(at, s), Reason.SYNTAX, "/*")
                }
                for (i in at until end) if (b[i] != '\n') b[i] = ' '
                at = s.indexOf("/*", end)
            }
            return b.toString()
        }

        /** The first of [any] in [from] until [to], outside quotes, or -1. */
        private fun find(from: Int, to: Int, any: String): Int {
            var quote = 0.toChar()
            for (i in from until to) {
                val c = text[i]
                when {
                    quote != 0.toChar() -> if (c == quote || c == '\n') quote = 0.toChar()
                    c == '"' || c == '\'' -> quote = c
                    c in any -> return i
                }
            }
            return -1
        }

        /** The brace closing the one at [open], or -1. */
        private fun closing(open: Int, to: Int): Int {
            var depth = 1
            var at = open
            while (true) {
                at = find(at + 1, to, "{}")
                if (at < 0) return -1
                if (text[at] == '{') depth++ else depth--
                if (depth == 0) return at
            }
        }

        private fun rules(from: Int, to: Int, dark: Boolean?) {
            var at = from
            while (true) {
                while (at < to && text[at].isWhitespace()) at++
                if (at >= to) return
                val stop = find(at, to, "{};")
                if (stop < 0) return problem(at, Reason.SYNTAX, text.substring(at, to))
                val head = text.substring(at, stop).trim()
                if (text[stop] != '{') {
                    problem(at, if (head.startsWith("@")) Reason.SELECTOR else Reason.SYNTAX, head.ifEmpty { text[stop].toString() })
                    at = stop + 1
                    continue
                }
                val close = closing(stop, to)
                if (close < 0) {
                    unclosed++
                    problem(at, Reason.SYNTAX, "$head {")
                }
                val end = if (close < 0) to else close
                if (head.startsWith("@")) {
                    val mode = MEDIA.matchEntire(head.lowercase())?.groupValues?.get(1)?.let { it == "dark" }
                    when {
                        mode == null || (dark != null && dark != mode) -> problem(at, Reason.SELECTOR, head)
                        else -> {
                            blocks += Block(mode, at, stop, end)
                            rules(stop + 1, end, mode)
                        }
                    }
                } else {
                    val parts = mutableListOf<Part?>()
                    for (s in head.split(',')) {
                        val name = s.trim().lowercase()
                        val part = Part.entries.firstOrNull { name in it.selectors }
                        if (part != null || name in ROOT) parts += part else problem(at, Reason.SELECTOR, s.trim())
                    }
                    val rule = Rule(dark, parts.toSet(), at, stop, end)
                    rules += rule
                    declarations(rule)
                }
                at = end + 1
            }
        }

        private fun declarations(rule: Rule) {
            var at = rule.open + 1
            val to = rule.close
            while (at < to) {
                while (at < to && (text[at].isWhitespace() || text[at] == ';')) at++
                if (at >= to) return
                val end = find(at, to, ";").let { if (it < 0) to else it }
                val whole = text.substring(at, end).trim()
                val colon = whole.indexOf(':')
                if (colon <= 0 || '{' in whole) {
                    problem(at, Reason.SYNTAX, whole)
                } else {
                    val name = whole.substring(0, colon).trim().lowercase().let { if (it == "background-color") "background" else it }
                    val value = whole.substring(colon + 1).replace(IMPORTANT, "").trim()
                    val line = lineOf(at, text)
                    val valueStart = (at + colon + 1 until at + whole.length).firstOrNull { !text[it].isWhitespace() } ?: (at + whole.length)
                    for (part in rule.parts) {
                        val target = if (part == null) ROOT_ALIASES[name] ?: name else name
                        val known = if (part == null) target.startsWith("--") else name in part.properties
                        if (known) {
                            out += Declaration(
                                rule.dark, part, target, value, line,
                                at, valueStart, at + whole.length, (end + 1).coerceAtMost(to), rule,
                            )
                        } else problem(at, Reason.PROPERTY, name)
                    }
                }
                at = end + 1
            }
        }
    }

    private val ROOT = setOf(":root", "body", "html")
    private val MEDIA = Regex("@media\\s*\\(\\s*prefers-color-scheme\\s*:\\s*(dark|light)\\s*\\)")
    private val IMPORTANT = Regex("!\\s*important\\s*$", RegexOption.IGNORE_CASE)

    private fun short(s: String) = s.replace(Regex("\\s+"), " ").trim().let { if (it.length > 40) it.take(39) + "…" else it }

    // ---- Values -----------------------------------------------------------------------------

    /** The variables of `:root` for one mode. [fonts]: the files added. */
    fun values(sheet: Sheet, dark: Boolean, fonts: List<Font> = emptyList()): Values {
        val problems = mutableListOf<Problem>()
        val own = own(sheet, dark)
        val colors = LinkedHashMap<String, Color>()
        for (name in COLORS) {
            val d = own[name] ?: continue
            val c = fill(d.value, own, emptyMap())?.let(::color)
            if (c != null) colors[name] = c else problems += Problem(d.line, Reason.VALUE, short(d.value))
        }
        fun <T> one(name: String, read: (String) -> T?): T? {
            val d = own[name] ?: return null
            return fill(d.value, own, emptyMap())?.let(read) ?: null.also { problems += Problem(d.line, badValue(name), short(d.value)) }
        }
        val radius = one(RADIUS, ::length)?.coerceIn(0f, 40f)
        val font = one(FONT) { font(it, fonts) }
        // A name of the author's own that nothing uses is most likely a typo in one of ours.
        for (d in own.values) {
            if (d.name in COLORS || d.name == RADIUS || d.name == FONT) continue
            if (sheet.declarations.none { it.name != d.name && d.name in it.value }) problems += Problem(d.line, Reason.PROPERTY, short(d.name))
        }
        return Values(colors, radius, font, problems)
    }

    /**
     * What the selectors set, for one mode. [defaults]: the colours the app came to for the
     * known variables, for `var()` of one the theme leaves out.
     */
    fun styles(
        sheet: Sheet, dark: Boolean, defaults: Map<String, Color>, problems: MutableList<Problem>, fonts: List<Font> = emptyList(),
    ): Map<Part, Style> {
        val own = own(sheet, dark)
        val out = HashMap<Part, Style>()
        for (d in sheet.declarations) {
            val part = d.part ?: continue
            if (d.dark != null && d.dark != dark) continue
            val v = fill(d.value, own, defaults)
            val now = out[part] ?: Style()
            val next = v?.let { if (it.lowercase() in NOTHING) clear(now, d.name) else apply(now, d.name, it, fonts) }
            if (next != null) out[part] = next else problems += Problem(d.line, badValue(d.name), short(d.value))
        }
        return out
    }

    private fun own(sheet: Sheet, dark: Boolean): Map<String, Declaration> =
        sheet.declarations.filter { it.part == null && (it.dark == null || it.dark == dark) }.associateBy { it.name }
            .filterValues { it.value.lowercase() !in NOTHING }

    /** The words for "as if it had not been set": the app's own look. */
    private val NOTHING = setOf("initial", "unset", "revert")

    private fun clear(s: Style, name: String): Style = when (name) {
        "color" -> s.copy(color = null)
        "background" -> s.copy(background = null)
        "border-color" -> s.copy(border = null)
        "border-width" -> s.copy(borderWidth = null)
        "border" -> s.copy(border = null, borderWidth = null)
        "border-radius" -> s.copy(radius = null)
        "font-family" -> s.copy(font = null)
        "font-size" -> s.copy(size = null)
        "line-height" -> s.copy(line = null)
        "font-weight" -> s.copy(weight = null)
        "font-style" -> s.copy(italic = null)
        "text-decoration" -> s.copy(underline = null)
        else -> s
    }

    private fun badValue(name: String) = if (name == FONT || name == "font-family") Reason.FONT else Reason.VALUE

    private fun apply(s: Style, name: String, v: String, fonts: List<Font>): Style? = when (name) {
        "color" -> color(v)?.let { s.copy(color = it) }
        "background" -> color(v)?.let { s.copy(background = it) }
        "border-color" -> color(v)?.let { s.copy(border = it) }
        "border-width" -> length(v)?.let { s.copy(borderWidth = it.coerceIn(0f, 8f)) }
        "border" -> border(s, v)
        "border-radius" -> length(v)?.let { s.copy(radius = it.coerceIn(0f, 40f)) }
        "font-family" -> font(v, fonts)?.let { s.copy(font = it) }
        "font-size" -> length(v, em = NOTE_SIZE)?.let { s.copy(size = it.coerceIn(10f, 48f)) }
        "line-height" -> line(v)?.let { s.copy(line = it.coerceIn(1f, 3f)) }
        "font-weight" -> weight(v)?.let { s.copy(weight = it) }
        "font-style" -> when (v.lowercase()) {
            "italic", "oblique" -> s.copy(italic = true)
            "normal" -> s.copy(italic = false)
            else -> null
        }
        "text-decoration" -> when (v.lowercase()) {
            "underline" -> s.copy(underline = true)
            "none" -> s.copy(underline = false)
            else -> null
        }
        else -> null
    }

    /** `1px solid red`, in any order; `none` or `0` for no border. */
    private fun border(s: Style, v: String): Style? {
        if (v.lowercase() == "none") return s.copy(borderWidth = 0f)
        var out = s
        for (word in v.split(WORDS).filter { it.isNotEmpty() }) {
            if (word.lowercase() == "solid") continue
            val w = length(word)
            val c = if (w == null) color(word) else null
            out = when {
                w != null -> out.copy(borderWidth = w.coerceIn(0f, 8f))
                c != null -> out.copy(border = c)
                else -> return null
            }
        }
        return out
    }

    /** Spaces outside brackets: `rgb(1, 2, 3)` is one word. */
    private val WORDS = Regex("\\s+(?![^(]*\\))")
    private val VAR = Regex("var\\(\\s*(--[\\w-]+)\\s*(?:,((?:[^()]|\\([^()]*\\))*))?\\)")

    /** [value] with every `var()` filled in, or null when one is missing, loops or grows too long. */
    private fun fill(value: String, own: Map<String, Declaration>, defaults: Map<String, Color>): String? {
        var v = value
        repeat(16) {
            if (v.length > MAX_VALUE) return null
            val m = VAR.find(v) ?: return v.takeIf { "var(" !in it }
            val name = m.groupValues[1]
            val with = own[name]?.value ?: defaults[name]?.let(::hex) ?: m.groupValues[2].trim().ifEmpty { return null }
            v = v.replaceRange(m.range, with)
        }
        return null
    }

    fun hex(c: Color): String {
        fun part(f: Float) = Math.round(f * 255).coerceIn(0, 255).toString(16).padStart(2, '0')
        return "#" + part(c.red) + part(c.green) + part(c.blue) + if (c.alpha < 1f) part(c.alpha) else ""
    }

    private const val NOTE_SIZE = 18f
    private val LENGTH = Regex("([+-]?(?:\\d+\\.?\\d*|\\.\\d+))(px|dp|sp|em|rem|pt)?")

    /** In dp or sp, which a CSS pixel is on a phone. */
    private fun length(v: String, em: Float = 16f): Float? {
        val m = LENGTH.matchEntire(v.trim().lowercase()) ?: return null
        val n = m.groupValues[1].toFloatOrNull()?.takeIf { it >= 0f && it < 10_000f } ?: return null
        return when (m.groupValues[2]) {
            "em", "rem" -> n * em
            "pt" -> n * 4 / 3
            else -> n
        }
    }

    private fun line(v: String): Float? {
        if (v.endsWith("%")) return v.dropLast(1).trim().toFloatOrNull()?.div(100)
        val n = v.toFloatOrNull()
        if (n != null) return n.takeIf { it > 0f && it < 100f }
        return length(v, em = NOTE_SIZE)?.div(NOTE_SIZE)
    }

    private fun weight(v: String): Int? = when (v.lowercase()) {
        "normal" -> 400
        "bold" -> 700
        else -> v.toIntOrNull()?.takeIf { it in 1..1000 }
    }

    /** The first family of the list there is: a file of the user's or what every phone carries. */
    private fun font(v: String, fonts: List<Font>): Font? = v.split(',').firstNotNullOfOrNull { word ->
        val name = word.trim().trim('"', '\'').trim()
        Stock.of(name) ?: fonts.firstOrNull { it.cssName.equals(name, ignoreCase = true) }
    }

    private val FUNCTION = Regex("(rgba?|hsla?)\\(([^()]*)\\)")

    fun color(value: String): Color? {
        val v = value.trim().lowercase()
        if (v.startsWith("#")) {
            val h = v.drop(1)
            if (h.any { it !in "0123456789abcdef" }) return null
            val long = when (h.length) {
                3, 4 -> h.map { "$it$it" }.joinToString("")
                6, 8 -> h
                else -> return null
            }
            val n = long.chunked(2).map { it.toInt(16) }
            return Color(n[0], n[1], n[2], n.getOrElse(3) { 255 })
        }
        if (v == "transparent") return Color.Transparent
        NAMES[v]?.let { return Color(0xFF000000 or it) }
        val m = FUNCTION.matchEntire(v) ?: return null
        val args = m.groupValues[2].split(Regex("[\\s,/]+")).filter { it.isNotEmpty() }
        if (args.size !in 3..4) return null
        fun part(s: String, full: Float): Float? =
            (if (s.endsWith("%")) s.dropLast(1).toFloatOrNull()?.div(100) else s.toFloatOrNull()?.div(full))?.takeIf { it.isFinite() }?.coerceIn(0f, 1f)
        val alpha = if (args.size == 4) part(args[3], 1f) ?: return null else 1f
        return if (m.groupValues[1].startsWith("rgb")) {
            Color(part(args[0], 255f) ?: return null, part(args[1], 255f) ?: return null, part(args[2], 255f) ?: return null, alpha)
        } else {
            val hue = args[0].removeSuffix("deg").toFloatOrNull()?.takeIf { it.isFinite() } ?: return null
            Color.hsl(((hue % 360) + 360) % 360, part(args[1], 100f) ?: return null, part(args[2], 100f) ?: return null, alpha)
        }
    }

    /** The colour names of CSS. */
    private val NAMES: Map<String, Long> by lazy {
        (
            "aliceblue f0f8ff antiquewhite faebd7 aqua 00ffff aquamarine 7fffd4 azure f0ffff beige f5f5dc bisque ffe4c4 black 000000 " +
                "blanchedalmond ffebcd blue 0000ff blueviolet 8a2be2 brown a52a2a burlywood deb887 cadetblue 5f9ea0 chartreuse 7fff00 " +
                "chocolate d2691e coral ff7f50 cornflowerblue 6495ed cornsilk fff8dc crimson dc143c cyan 00ffff darkblue 00008b " +
                "darkcyan 008b8b darkgoldenrod b8860b darkgray a9a9a9 darkgreen 006400 darkgrey a9a9a9 darkkhaki bdb76b " +
                "darkmagenta 8b008b darkolivegreen 556b2f darkorange ff8c00 darkorchid 9932cc darkred 8b0000 darksalmon e9967a " +
                "darkseagreen 8fbc8f darkslateblue 483d8b darkslategray 2f4f4f darkslategrey 2f4f4f darkturquoise 00ced1 " +
                "darkviolet 9400d3 deeppink ff1493 deepskyblue 00bfff dimgray 696969 dimgrey 696969 dodgerblue 1e90ff " +
                "firebrick b22222 floralwhite fffaf0 forestgreen 228b22 fuchsia ff00ff gainsboro dcdcdc ghostwhite f8f8ff gold ffd700 " +
                "goldenrod daa520 gray 808080 green 008000 greenyellow adff2f grey 808080 honeydew f0fff0 hotpink ff69b4 " +
                "indianred cd5c5c indigo 4b0082 ivory fffff0 khaki f0e68c lavender e6e6fa lavenderblush fff0f5 lawngreen 7cfc00 " +
                "lemonchiffon fffacd lightblue add8e6 lightcoral f08080 lightcyan e0ffff lightgoldenrodyellow fafad2 lightgray d3d3d3 " +
                "lightgreen 90ee90 lightgrey d3d3d3 lightpink ffb6c1 lightsalmon ffa07a lightseagreen 20b2aa lightskyblue 87cefa " +
                "lightslategray 778899 lightslategrey 778899 lightsteelblue b0c4de lightyellow ffffe0 lime 00ff00 limegreen 32cd32 " +
                "linen faf0e6 magenta ff00ff maroon 800000 mediumaquamarine 66cdaa mediumblue 0000cd mediumorchid ba55d3 " +
                "mediumpurple 9370db mediumseagreen 3cb371 mediumslateblue 7b68ee mediumspringgreen 00fa9a mediumturquoise 48d1cc " +
                "mediumvioletred c71585 midnightblue 191970 mintcream f5fffa mistyrose ffe4e1 moccasin ffe4b5 navajowhite ffdead " +
                "navy 000080 oldlace fdf5e6 olive 808000 olivedrab 6b8e23 orange ffa500 orangered ff4500 orchid da70d6 " +
                "palegoldenrod eee8aa palegreen 98fb98 paleturquoise afeeee palevioletred db7093 papayawhip ffefd5 peachpuff ffdab9 " +
                "peru cd853f pink ffc0cb plum dda0dd powderblue b0e0e6 purple 800080 rebeccapurple 663399 red ff0000 " +
                "rosybrown bc8f8f royalblue 4169e1 saddlebrown 8b4513 salmon fa8072 sandybrown f4a460 seagreen 2e8b57 seashell fff5ee " +
                "sienna a0522d silver c0c0c0 skyblue 87ceeb slateblue 6a5acd slategray 708090 slategrey 708090 snow fffafa " +
                "springgreen 00ff7f steelblue 4682b4 tan d2b48c teal 008080 thistle d8bfd8 tomato ff6347 turquoise 40e0d0 " +
                "violet ee82ee wheat f5deb3 white ffffff whitesmoke f5f5f5 yellow ffff00 yellowgreen 9acd32"
            ).split(' ').chunked(2).associate { (name, hex) -> name to hex.toLong(16) }
    }
}

private val HEADING = setOf("color", "font-family", "font-size", "font-weight", "font-style")
private val BOX = setOf("color", "background", "border", "border-color", "border-width", "border-radius")

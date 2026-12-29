package app.palimpsest.ui

import app.palimpsest.ui.ThemeCss.Declaration
import app.palimpsest.ui.ThemeCss.Part
import app.palimpsest.ui.ThemeCss.Rule
import app.palimpsest.ui.ThemeCss.Sheet

/**
 * Changes one thing in a theme's CSS and leaves the rest as it was written, comments and all:
 * what lets the theme be made by tapping and by typing, in turns.
 */
object ThemeEdit {
    /** What a shorthand sets besides its own name. */
    private val SHORTHAND = mapOf("border-color" to "border", "border-width" to "border")

    private fun isColor(part: Part?, name: String) =
        if (part == null) name in ThemeCss.COLORS else name == "color" || name == "background" || name == "border-color"

    /**
     * [name] of [part] (null: `:root`) becomes [value]. In a theme with a dark side of its own a
     * colour changes in the mode [dark] only; sizes and fonts are the same in both unless
     * written otherwise.
     */
    fun set(css: String, dark: Boolean, part: Part?, name: String, value: String): String {
        val text = mend(css)
        val sheet = ThemeCss.parse(text)
        val last = applicable(sheet, dark, part, name).lastOrNull()
        val inPlace = last != null && last.name == name && last.rule.parts.size == 1
        // Whether changing [last], which holds in both modes, leaves the other one alone.
        val otherOwn = sheet.declarations.any { it.part == part && it.name == name && it.dark == !dark && it.start > (last?.start ?: -1) }
        val mode: Boolean? = when {
            !sheet.hasModes -> null
            last?.dark != null -> dark
            isColor(part, name) -> if (inPlace && otherOwn) null else dark
            else -> if (otherOwn && !inPlace) dark else null
        }
        if (inPlace && last!!.dark == mode) return text.replaceRange(last.valueStart, last.valueEnd, value)

        val from = last?.start ?: -1
        val decl = "$name: $value;"
        sheet.rules.lastOrNull { it.dark == mode && it.parts == setOf(part) && it.close > from }?.let { return into(text, sheet, it, decl) }
        val selector = part?.selectors?.first() ?: ":root"
        if (mode == null) return text.trimEnd().let { if (it.isEmpty()) "" else it + "\n\n" } + "$selector {\n  $decl\n}\n"
        val block = sheet.blocks.lastOrNull { it.dark == mode && it.close > from }
            ?: return text.trimEnd() + "\n\n" + media(mode) + " {\n  $selector {\n    $decl\n  }\n}\n"
        val end = endOfBody(text, block.open, block.close)
        return text.substring(0, end) + "\n  $selector {\n    $decl\n  }\n" + text.substring(block.close)
    }

    /** [name] of [part] goes back to the app's own, in the mode [dark] if the modes differ. */
    fun reset(css: String, dark: Boolean, part: Part?, name: String): String {
        var text = mend(css)
        while (true) {
            val sheet = ThemeCss.parse(text)
            val all = applicable(sheet, dark, part, name)
            if (all.isEmpty()) return text
            val removable = all.all {
                it.name == name && it.rule.parts.size == 1 && (it.dark == dark || !sheet.hasModes || !isColor(part, name))
            }
            if (!removable) return set(text, dark, part, name, "initial")
            text = without(text, all.last())
        }
    }

    /** A side of its own for the mode [dark], with [colors] to start from. */
    fun split(css: String, dark: Boolean, colors: List<Pair<String, String>>): String {
        val text = mend(css).trimEnd()
        val body = if (colors.isEmpty()) "" else "  :root {\n" + colors.joinToString("") { (name, value) -> "    $name: $value;\n" } + "  }\n"
        return (if (text.isEmpty()) "" else text + "\n\n") + media(dark) + " {\n$body}\n"
    }

    /** One look for both modes: the one the theme has in the mode [keep]. The other is dropped. */
    fun join(css: String, keep: Boolean): String {
        var text = mend(css)
        while (true) {
            val b = ThemeCss.parse(text).blocks.lastOrNull() ?: return text.trim().let { if (it.isEmpty()) "" else it + "\n" }
            val inside = if (b.dark == keep) text.substring(b.open + 1, b.close).trim('\n').lines().joinToString("\n") { it.removePrefix("  ") }.trimEnd() else ""
            text = text.substring(0, b.start) + inside + text.substring(b.close + 1).let { if (inside.isEmpty()) it.trimStart('\n') else it }
        }
    }

    private fun media(dark: Boolean) = "@media (prefers-color-scheme: ${if (dark) "dark" else "light"})"

    private fun applicable(sheet: Sheet, dark: Boolean, part: Part?, name: String): List<Declaration> =
        sheet.declarations.filter { it.part == part && (it.dark == null || it.dark == dark) && (it.name == name || it.name == SHORTHAND[name]) }

    /** Closes what was left open, so that there is a place to write to. */
    private fun mend(css: String): String {
        var text = ThemeCss.tidy(css)
        val sheet = ThemeCss.parse(text)
        if (sheet.openComment) text += " */"
        val unclosed = ThemeCss.parse(text).unclosed
        return if (unclosed > 0) text.trimEnd() + "\n" + "}\n".repeat(unclosed) else text
    }

    /** Past the last thing between the braces, comments counted. */
    private fun endOfBody(text: String, open: Int, close: Int): Int {
        var end = close
        while (end > open + 1 && text[end - 1].isWhitespace()) end--
        return end
    }

    private fun into(text: String, sheet: Sheet, rule: Rule, decl: String): String {
        // A semicolon the last declaration did without, right after it and not after its comment.
        var code = rule.close
        while (code > rule.open + 1 && sheet.code[code - 1].isWhitespace()) code--
        val bare = code > rule.open + 1 && sheet.code[code - 1] != ';'
        val end = endOfBody(text, rule.open, rule.close)
        val body = text.substring(rule.open + 1, code) + (if (bare) ";" else "") + text.substring(code, end)
        val lines = '\n' in text.substring(rule.open, rule.close)
        val lineStart = text.lastIndexOf('\n', rule.start - 1) + 1
        val indent = text.substring(lineStart, rule.start).takeWhile { it == ' ' || it == '\t' }
        val added = if (lines) "\n$indent  $decl\n$indent" else " $decl "
        return text.substring(0, rule.open + 1) + body + added + text.substring(rule.close)
    }

    private fun without(text: String, d: Declaration): String {
        val rule = d.rule
        val left = text.substring(rule.open + 1, d.start) + text.substring(d.end, rule.close)
        // The rule had nothing else in it.
        var (from, to) = if (left.isBlank()) rule.start to rule.close + 1 else d.start to d.end
        while (from > 0 && (text[from - 1] == ' ' || text[from - 1] == '\t')) from--
        val ownLine = (from == 0 || text[from - 1] == '\n') && text.substring(to).takeWhile { it != '\n' }.isBlank()
        if (ownLine) {
            to = text.indexOf('\n', to).let { if (it < 0) text.length else it + 1 }
            // No double empty line where a whole rule was.
            if (left.isBlank() && (from < 2 || text[from - 2] == '\n')) while (to < text.length && text[to] == '\n') to++
        }
        return text.substring(0, from) + text.substring(to)
    }
}

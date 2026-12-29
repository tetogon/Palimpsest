package app.palimpsest.ui

import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.ui.graphics.Color
import app.palimpsest.ui.ThemeCss.Part
import app.palimpsest.ui.ThemeCss.Style
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ThemeEditTest {
    private val light = lightColorScheme()
    private val dark = darkColorScheme()

    private fun wear(css: String, night: Boolean) = dress(ThemeCss.parse(css), night, { if (it) dark else light })

    /** Everything a theme sets, for comparing. */
    private fun state(css: String, night: Boolean): Map<String, Any?> {
        val v = ThemeCss.values(ThemeCss.parse(css), night)
        val look = wear(css, night).look
        return v.colors.mapKeys { ":root " + it.key } + mapOf("radius" to v.radius, "font" to v.font) + Part.entries.associate { it.name to look[it] }
    }

    private fun raw(css: String, night: Boolean, part: Part?, name: String): Any? {
        if (part == null) return ThemeCss.values(ThemeCss.parse(css), night).colors[name]
        val s: Style = wear(css, night).look[part]
        return when (name) {
            "color" -> s.color
            "background" -> s.background
            "border-color" -> s.border
            "border-width" -> s.borderWidth
            "font-size" -> s.size
            else -> error(name)
        }
    }

    @Test
    fun `values are changed where they are written`() {
        val css = ":root {\n  --accent: red; /* mine */\n  --text: #111\n}\n"
        assertEquals(css.replace("red", "#00ff00"), ThemeEdit.set(css, false, null, "--accent", "#00ff00"))
        assertEquals(css.replace("#111", "#222"), ThemeEdit.set(css, false, null, "--text", "#222"))
        assertEquals("body { background: blue !important }".replace("blue !important", "#fff"), ThemeEdit.set("body { background: blue !important }", false, null, "--background", "#fff"))
    }

    @Test
    fun `new values join the rule there is`() {
        assertEquals(":root {\n  --accent: #111;\n}\n", ThemeEdit.set("", false, null, "--accent", "#111"))
        assertEquals(
            ":root {\n  --text: #111; /* dark */\n  --accent: #222;\n}\n",
            ThemeEdit.set(":root {\n  --text: #111 /* dark */\n}\n", false, null, "--accent", "#222"),
        )
        assertEquals("a { color: red; text-decoration: none; }", ThemeEdit.set("a { color: red }", false, Part.LINK, "text-decoration", "none"))
        assertEquals("a { color: #111; }", ThemeEdit.set("a {}", false, Part.LINK, "color", "#111"))
    }

    @Test
    fun `a shared rule stays as it is for the others`() {
        val css = "h1, h2 { color: red }\n"
        val out = ThemeEdit.set(css, false, Part.H1, "color", "#00ff00")
        assertEquals(Color.Green, raw(out, false, Part.H1, "color"))
        assertEquals(Color.Red, raw(out, false, Part.H2, "color"))
        val back = ThemeEdit.reset(css, false, Part.H1, "color")
        assertNull(raw(back, false, Part.H1, "color"))
        assertEquals(Color.Red, raw(back, false, Part.H2, "color"))
    }

    @Test
    fun `resetting takes the text away, and the empty rule with it`() {
        assertEquals("h1 { color: red }\n", ThemeEdit.reset("h1 { color: red }\n\na {\n  color: blue;\n}\n", false, Part.LINK, "color").trimEnd() + "\n")
        assertEquals("a {\n  color: blue;\n}\n", ThemeEdit.reset("a {\n  color: blue;\n  text-decoration: none;\n}\n", false, Part.LINK, "text-decoration"))
        assertEquals("", ThemeEdit.reset(":root {\n  --accent: red;\n}\n", false, null, "--accent"))
        assertNull(raw(ThemeEdit.reset(".card { border: 2px solid red }", false, Part.CARD, "border-color"), false, Part.CARD, "border-color"))
        assertEquals(2f, raw(ThemeEdit.reset(".card { border: 2px solid red }", false, Part.CARD, "border-color"), false, Part.CARD, "border-width"))
    }

    /** Whatever the theme looks like, a colour changes in one mode and nothing else does. */
    @Test
    fun `one change changes one thing`() {
        val themes = readyThemeTexts + listOf(
            "",
            "h1, h2, .card { color: red; }",
            "@media (prefers-color-scheme: dark) { }",
            "@media (prefers-color-scheme: dark) { .card { color: red } }\n.card { color: blue; border: 1px solid green }",
            ".card { color: blue }\n@media (prefers-color-scheme: light) { .card, a { color: red } }",
            ":root { --text: #123456; --mine: red }\n.card{background:var(--mine);color:var(--text)}@media (prefers-color-scheme:dark){:root{--text:#abcdef}}",
            ".card { border: 3px solid red }\n@media (prefers-color-scheme: dark) { .card { border: none } }",
        )
        val changes = listOf(null to "--background", null to "--text", null to "--muted", Part.CARD to "color", Part.CARD to "background", Part.CARD to "border-color", Part.H1 to "color")
        val pink = Color(0xFFCC6699)
        for (css in themes) for ((part, name) in changes) for (night in listOf(false, true)) {
            val at = "$name of $part, night $night, in:\n$css"
            val split = ThemeCss.parse(css).hasModes
            val out = ThemeEdit.set(css, night, part, name, "#cc6699")
            assertEquals("$at\ngave\n$out", pink, raw(out, night, part, name))
            assertTrue(out, ThemeCss.parse(out).problems.isEmpty())
            if (split) assertEquals("$at\ngave\n$out", state(css, !night), state(out, !night))
            else assertEquals(pink, raw(out, !night, part, name))
            val gone = ThemeEdit.reset(out, night, part, name)
            assertNull("$at\ngave\n$gone", raw(gone, night, part, name))
            if (split) assertEquals("$at\ngave\n$gone", state(css, !night), state(gone, !night))
            // Again and again: a colour being dragged must not pile up text.
            assertEquals(out.length, ThemeEdit.set(out, night, part, name, "#112233").length)
        }
    }

    @Test
    fun `sizes hold in both modes`() {
        val css = readyThemeTexts.first()
        val out = ThemeEdit.set(css, true, Part.NOTE, "font-size", "22px")
        assertEquals(22f, raw(out, false, Part.NOTE, "font-size"))
        assertEquals(22f, raw(out, true, Part.NOTE, "font-size"))
    }

    @Test
    fun `modes split and join`() {
        val css = ":root {\n  --background: #ffffff;\n  --muted: #777777;\n}\n"
        val two = ThemeEdit.split(css, true, listOf("--background" to "#111111", "--muted" to "initial"))
        assertEquals(state(css, false), state(two, false))
        assertEquals(Color(0xFF111111), raw(two, true, null, "--background"))
        assertNull(raw(two, true, null, "--muted"))
        assertEquals(css, ThemeEdit.join(two, keep = false))
        for (theme in readyThemeTexts) for (keep in listOf(false, true)) {
            val one = ThemeEdit.join(theme, keep)
            assertTrue(!ThemeCss.parse(one).hasModes && ThemeCss.parse(one).problems.isEmpty())
            assertEquals(state(theme, keep), state(one, keep))
            assertEquals(state(theme, keep), state(one, !keep))
        }
    }

    @Test
    fun `broken text is closed first`() {
        for (css in listOf("h1 { color: red", "@media (prefers-color-scheme: dark) { h1 { color: red", "h1 { color: red } /* oops", "a{ color: 'red", "{", "}", "a{color:}")) {
            for (night in listOf(false, true)) {
                val out = ThemeEdit.set(css, night, Part.H1, "color", "#cc6699")
                assertEquals("$css gave $out", Color(0xFFCC6699), raw(out, night, Part.H1, "color"))
                assertNull("$css gave $out", raw(ThemeEdit.reset(out, night, Part.H1, "color"), night, Part.H1, "color"))
            }
        }
    }
}

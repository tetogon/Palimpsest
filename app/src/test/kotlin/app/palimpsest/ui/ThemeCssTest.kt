package app.palimpsest.ui

import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import app.palimpsest.ui.ThemeCss.Part
import app.palimpsest.ui.ThemeCss.Problem
import app.palimpsest.ui.ThemeCss.Reason
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class ThemeCssTest {
    private val light = lightColorScheme()
    private val dark = darkColorScheme()
    private val base = { d: Boolean -> if (d) dark else light }

    private fun wear(css: String, night: Boolean = false) = dress(ThemeCss.parse(css), night, base)
    private fun problems(css: String) = ThemeCss.parse(css).problems + wear(css).problems

    @Test
    fun `colours in every notation`() {
        val red = Color(0xFFFF0000)
        for (s in listOf("#f00", "#FF0000", "#ff0000ff", "red", "rgb(255, 0, 0)", "rgb(100% 0% 0%)", "rgba(255,0,0,1)", "hsl(0, 100%, 50%)", "hsl(360deg 100% 50%)")) {
            assertEquals(s, red, ThemeCss.color(s))
        }
        assertEquals(0x80 / 255f, ThemeCss.color("#ff000080")!!.alpha, 0.01f)
        for (s in listOf("", "#", "#12", "#ggg", "#12345", "rgb(1,2)", "rgb(a,b,c)", "url(x)", "reddish", "hsl(NaN,1%,1%)")) assertNull(s, ThemeCss.color(s))
    }

    @Test
    fun `an empty theme is the app's own`() {
        assertSame(light, wear("").scheme)
        assertSame(dark, wear("/* nothing */", night = true).scheme)
        assertEquals(1f, wear("").look.corners)
    }

    @Test
    fun `variables colour the app and the rest is derived`() {
        val d = wear(":root { --background: #101010; --text: #eeeeee; --accent: #ff8800; --radius: 8px }")
        assertEquals(Color(0xFF101010), d.scheme.background)
        assertEquals(Color(0xFF101010), d.scheme.surface)
        assertEquals(Color(0xFFEEEEEE), d.scheme.onSurface)
        assertEquals(Color(0xFFFF8800), d.scheme.primary)
        assertEquals(Color.Black, d.scheme.onPrimary)
        assertEquals(0.5f, d.look.corners)
        // Dark by its background though the phone is in light mode.
        assertEquals(dark.error, d.scheme.error)
        assertTrue(d.scheme.surfaceContainerHigh.luminance() > d.scheme.background.luminance())
        assertTrue(d.problems.isEmpty())
    }

    @Test
    fun `plain properties of root mean the variables`() {
        val d = wear("body { background-color: black; color: white; accent-color: lime !important; border-radius: 0; font-family: 'Fira Code', monospace }")
        assertEquals(Color.Black, d.scheme.background)
        assertEquals(Color.Green, d.scheme.primary)
        assertEquals(0f, d.look.corners)
        assertEquals(ThemeCss.Stock.MONO, d.look.font)
    }

    @Test
    fun `media rules hold for their mode only`() {
        val css = """
            :root { --background: white; }
            h1 { color: navy }
            @media (prefers-color-scheme: dark) {
              :root { --background: black; }
              h1 { color: yellow }
            }
        """
        assertTrue(ThemeCss.parse(css).hasModes)
        assertEquals(Color.White, wear(css).scheme.background)
        assertEquals(Color.Black, wear(css, night = true).scheme.background)
        assertEquals(ThemeCss.color("navy"), wear(css).look[Part.H1].color)
        assertEquals(Color.Yellow, wear(css, night = true).look[Part.H1].color)
    }

    @Test
    fun `selectors, shorthands and var`() {
        val d = wear(
            """
            :root { --background: white; --accent: #336699; --mine: #aa0000; }
            h1, .title { color: var(--mine); font-size: 2em; font-weight: bold }
            .note { font-size: 20px; line-height: 150% }
            .card { border: 2px solid rgb(1, 2, 3); border-radius: 4px; background: var(--nope, #eee) }
            .tag { border: none; background: var(--accent) }
            a { text-decoration: none; color: var(--second) }
            """,
        )
        assertEquals(Color(0xFFAA0000), d.look[Part.H1].color)
        assertEquals(Color(0xFFAA0000), d.look[Part.TITLE].color)
        assertEquals(36f, d.look[Part.H1].size)
        assertEquals(700, d.look[Part.H1].weight)
        assertEquals(20f, d.look[Part.NOTE].size)
        assertEquals(1.5f, d.look[Part.NOTE].line)
        assertEquals(2f, d.look[Part.CARD].borderWidth)
        assertEquals(Color(1, 2, 3), d.look[Part.CARD].border)
        assertEquals(Color(0xFFEEEEEE), d.look[Part.CARD].background)
        assertEquals(0f, d.look[Part.TAG].borderWidth)
        assertEquals(Color(0xFF336699), d.look[Part.TAG].background)
        assertEquals(false, d.look[Part.LINK].underline)
        // Left out by the theme, so it is what the app came to.
        assertEquals(d.scheme.tertiary, d.look[Part.LINK].color)
        assertEquals(emptyList<Problem>(), d.problems)
    }

    @Test
    fun `mistakes are named with their line and cost nothing else`() {
        val css = """
            :root {
              --backgroud: red;
              --text: #12;
              --accent: green;
            }
            .crad { color: red }
            h1 { margin: 4px; color: blue; nonsense }
            @import url(http://example.org/x.css);
            /* never closed
        """.trimIndent()
        val found = problems(css).toSet()
        assertEquals(
            setOf(
                Problem(2, Reason.PROPERTY, "--backgroud"),
                Problem(3, Reason.VALUE, "#12"),
                Problem(6, Reason.SELECTOR, ".crad"),
                Problem(7, Reason.PROPERTY, "margin"),
                Problem(7, Reason.SYNTAX, "nonsense"),
                Problem(8, Reason.SELECTOR, "@import url(http://example.org/x.css)"),
                Problem(9, Reason.SYNTAX, "/*"),
            ),
            found,
        )
        assertEquals(ThemeCss.color("green"), wear(css).scheme.primary)
        assertEquals(Color.Blue, wear(css).look[Part.H1].color)
    }

    @Test
    fun `text that would not show is replaced`() {
        val d = wear(":root { --background: #222; --text: #232323; --accent: #222; --surface: #eee }")
        assertEquals(Color.White, d.scheme.onSurface)
        assertEquals(Color.White, d.scheme.primary)
        assertEquals(setOf("--text", "--accent", "--surface"), d.problems.filter { it.reason == Reason.UNREADABLE }.map { it.what }.toSet())
        // A dark card in a light theme gets light text by itself.
        val card = wear(".card { background: #111 }").look[Part.CARD]
        assertEquals(Color.White, card.text(Color.Black))
    }

    @Test
    fun `hostile input ends`() {
        val loop = ":root { --a: var(--b); --b: var(--a); --text: var(--a) }"
        assertTrue(problems(loop).any { it.reason == Reason.VALUE })
        val bomb = ":root {" + (0 until 30).joinToString("") { "--v$it: var(--v${it + 1}) var(--v${it + 1});" } + "--text: var(--v0) }"
        assertTrue(problems(bomb).any { it.reason == Reason.VALUE })
        for (s in listOf("{", "}", "}}}}", "{{{{", ":root", ":root{", "a{:}", "a{color", "@media", "@media (prefers-color-scheme: dark)", "'", "\"{", "/*", "*/", "a{color:rgb(}", ",{}", "\u0000")) problems(s)
        problems("{".repeat(ThemeCss.MAX_LENGTH))
        problems(("@media (prefers-color-scheme: dark) {").repeat(800))
        problems("a{color:" + "(".repeat(20_000))
        problems("a{border:" + " 1px".repeat(5_000) + "}")
    }

    @Test
    fun `the ready-made themes are clean`() {
        assertEquals(5, readyThemeTexts.size)
        for (css in readyThemeTexts) for (night in listOf(false, true)) {
            assertEquals(css, emptyList<Problem>(), ThemeCss.parse(css).problems + wear(css, night).problems)
        }
    }

    @Test
    fun `a font file is used by its name and missed when gone`() {
        val lora = object : ThemeCss.Font { override val cssName = "Lora 2" }
        val css = ":root { --font: 'lora 2', serif }\n.note { font-family: \"Lora 2\" }"
        val with = dress(ThemeCss.parse(css), false, base, listOf(lora))
        assertSame(lora, with.look.font)
        assertSame(lora, with.look[Part.NOTE].font)
        assertTrue(with.problems.isEmpty())
        val without = wear(css)
        assertEquals(ThemeCss.Stock.SERIF, without.look.font)
        assertEquals(listOf(Problem(2, Reason.FONT, "\"Lora 2\"")), without.problems)
    }

    @Test
    fun `a font is named after its file`() {
        assertEquals("Lora", Fonts.nameFor("Lora-Regular.ttf", emptyList()))
        assertEquals("Lora", Fonts.nameFor("Lora-VariableFont_wght.ttf", emptyList()))
        assertEquals("Lora 2", Fonts.nameFor("Lora.otf", listOf("lora")))
        assertEquals("PT Serif Bold", Fonts.nameFor("PT_Serif-Bold.TTF", emptyList()))
        assertEquals("Roboto 2", Fonts.nameFor("Roboto.ttf", emptyList()))
        assertEquals("Шрифт", Fonts.nameFor("Шрифт.ttf", emptyList()))
        assertEquals("a b", Fonts.nameFor("../a\"; }b.ttf", emptyList()))
        assertEquals("Font", Fonts.nameFor("....ttf", emptyList()))
        assertTrue(Fonts.isFont(byteArrayOf(0, 1, 0, 0, 9)) && Fonts.isFont("OTTO".toByteArray()))
        assertTrue(!Fonts.isFont("wOF2".toByteArray()) && !Fonts.isFont(byteArrayOf(0, 1)))
    }
}

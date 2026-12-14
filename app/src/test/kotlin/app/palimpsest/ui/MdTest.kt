package app.palimpsest.ui

import androidx.compose.ui.graphics.Color
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MdTest {
    @Test
    fun blocks() {
        val body = """
            # Title
            Some *text*
            continues here

            - one
            - [ ] todo
            - [x] done
            2. second
            > quote
            > more
            ---
            ```
            code **not bold**
            ```
        """.trimIndent()
        val blocks = Md.parse(body)
        assertEquals(MdBlock.Heading(1, "Title"), blocks[0])
        assertEquals(MdBlock.Paragraph("Some *text*\ncontinues here"), blocks[1])
        assertEquals(MdBlock.Bullet(0, "one"), blocks[2])
        assertEquals(MdBlock.Task(0, false, "todo", 5), blocks[3])
        assertEquals(MdBlock.Task(0, true, "done", 6), blocks[4])
        assertEquals(MdBlock.Numbered(0, "2", "second"), blocks[5])
        assertEquals(MdBlock.Quote("quote\nmore"), blocks[6])
        assertEquals(MdBlock.Rule, blocks[7])
        assertEquals(MdBlock.Code("code **not bold**"), blocks[8])
        assertEquals(9, blocks.size)
    }

    @Test
    fun previewsDrawStylesWithoutMarkers() {
        val text = previewText("# Liste\n**Brot** und *Käse*, `code`, [link](https://x.y)")
        assertEquals("Liste\nBrot und Käse, code, link", text.text)
        val bold = text.spanStyles.filter { it.item.fontWeight == androidx.compose.ui.text.font.FontWeight.Bold }
        assertEquals(listOf("Liste", "Brot"), bold.map { text.text.substring(it.start, it.end) })
        assertTrue(text.getLinkAnnotations(0, text.length).isEmpty())
        assertEquals("Liste", previewPlain("# Liste"))
    }

    @Test
    fun emptyTaskAndBoldAreNotBullets() {
        assertEquals(listOf(MdBlock.Task(0, false, "", 0)), Md.parse("- [ ]"))
        assertTrue(Md.parse("**bold** start").single() is MdBlock.Paragraph)
    }

    @Test
    fun toggleTaskTouchesOnlyThatLine() {
        val body = "- [ ] a\nnot a [ ] task\n- [x] b"
        assertEquals("- [x] a\nnot a [ ] task\n- [x] b", Md.toggleTask(body, 0))
        assertEquals("- [ ] a\nnot a [ ] task\n- [ ] b", Md.toggleTask(body, 2))
        assertEquals(body, Md.toggleTask(body, 1))
        assertEquals(body, Md.toggleTask(body, 9))
    }

    @Test
    fun inlineTokens() {
        val found = Md.INLINE.findAll("a **b** *c* ~~d~~ `e` [f](https://x.y) https://z.org/p.").map { it.value }.toList()
        assertEquals(listOf("**b**", "*c*", "~~d~~", "`e`", "[f](https://x.y)", "https://z.org/p"), found)
    }

    @Test
    fun inlineFormulas() {
        fun formulas(s: String) = Md.INLINE.findAll(s).mapNotNull { it.groups[10]?.value }.toList()
        assertEquals(listOf("x^2", "a_1 + b_2"), formulas("so \$x^2\$ and \$a_1 + b_2\$."))
        // Prices and lone dollars stay text.
        assertEquals(emptyList<String>(), formulas("from \$5 to \$10, US\$3, \$ x\$, \$x \$, \\\$y\$"))
        // Inside code nothing is a formula; in bold it still is.
        assertEquals(emptyList<String>(), formulas("`\$x\$`"))
        assertEquals("x", Md.INLINE.find("**\$x\$**")!!.groups[2]!!.value.let { formulas(it).single() })
    }

    @Test
    fun displayFormulas() {
        val blocks = Md.parse("before\n\$\$E = mc^2\$\$\n\$\$\n\\frac{a}{b}\n\\sum x\n\$\$\nafter\n\$\$\nunclosed")
        assertEquals(MdBlock.Paragraph("before"), blocks[0])
        assertEquals(MdBlock.Math("E = mc^2"), blocks[1])
        assertEquals(MdBlock.Math("\\frac{a}{b}\n\\sum x"), blocks[2])
        assertEquals(MdBlock.Paragraph("after\n\$\$\nunclosed"), blocks[3])
        assertEquals(4, blocks.size)
    }

    @Test
    fun previewsShowFormulasAsTex() {
        assertEquals("sum x^2\nE=mc^2\nnext", previewPlain("sum \$x^2\$\n\$\$\nE=mc^2\n\$\$\nnext"))
        // A block the preview cut off loses its opening `$$` and stays text.
        assertEquals("a\n\\frac{1}{2}", previewPlain("a\n\$\$\n\\frac{1}{2}"))
        assertEquals(listOf("x^2", "E=mc^2", "y"), previewFormulas("sum \$x^2\$\n\$\$E=mc^2\$\$\n\$y\$"))
    }

    @Test
    fun tables() {
        val blocks = Md.parse("before\n| a | b \\| c | d |\n|:--|:-:|--:|\n| 1 | **2** |\n| x | y | z | extra |\nafter\n\nno | table\n--- | ---- | -")
        assertEquals(MdBlock.Paragraph("before"), blocks[0])
        assertEquals(
            MdBlock.Table(
                listOf("a", "b | c", "d"),
                listOf(MdAlign.START, MdAlign.CENTER, MdAlign.END),
                listOf(listOf("1", "**2**", ""), listOf("x", "y", "z")),
            ),
            blocks[1],
        )
        assertEquals(MdBlock.Paragraph("after"), blocks[2])
        // A delimiter row with another number of cells is not a table.
        assertEquals(MdBlock.Paragraph("no | table\n--- | ---- | -"), blocks[3])
        assertEquals(4, blocks.size)
        // A rule under a line is still a rule.
        assertEquals(listOf(MdBlock.Paragraph("text"), MdBlock.Rule), Md.parse("text\n---"))
    }

    @Test
    fun codeIsHighlightedByLanguage() {
        assertEquals(MdBlock.Code("val x = 1", "kotlin"), Md.parse("```Kotlin\nval x = 1\n```").single())
        val colors = CodeColors(Color.Red, Color.Green, Color.Blue, Color.Gray)
        fun spans(code: String, lang: String) = highlight(code, lang, colors).let { a ->
            a.spanStyles.map { a.text.substring(it.start, it.end) to it.item.color }
        }
        assertEquals(
            listOf("fun" to Color.Red, "\"a // b\"" to Color.Green, "42" to Color.Blue, "// note" to Color.Gray),
            spans("fun f() = \"a // b\" + 42 // note", "kotlin"),
        )
        assertEquals(listOf("def" to Color.Red, "None" to Color.Blue, "# x2" to Color.Gray), spans("def f(): return None # x2", "py").filter { it.first != "return" })
        // A lifetime is not a char literal; a char is.
        assertEquals(listOf("fn" to Color.Red, "'x'" to Color.Green), spans("fn f<'a>(c = 'x')", "rust"))
        assertEquals(listOf("SELECT" to Color.Red, "'v'" to Color.Green), spans("SELECT 'v'", "sql"))
        assertEquals(emptyList<Pair<String, Color>>(), spans("val x = 1", ""))
    }

    @Test
    fun embedsAndAlignment() {
        val id = "0123456789abcdef0123456789abcdef"
        val body = listOf(
            ":-: # Centred title",
            Md.embedLine(id, MdAlign.START, MdSize.S),
            "plain",
            "--: right one",
            "--: right two",
            "![](att:$id)",
            "![left m](att:${id.dropLast(1)})",
        ).joinToString("\n")
        val blocks = Md.parse(body)
        assertEquals(MdBlock.Heading(1, "Centred title", MdAlign.CENTER), blocks[0])
        assertEquals(MdBlock.Embed(id, MdAlign.START, MdSize.S), blocks[1])
        assertEquals(MdBlock.Paragraph("plain"), blocks[2])
        assertEquals(MdBlock.Paragraph("right one\nright two", MdAlign.END), blocks[3])
        assertEquals(MdBlock.Embed(id, MdAlign.CENTER, MdSize.L), blocks[4])
        assertTrue(blocks[5] is MdBlock.Paragraph) // a bad id is just text
        assertEquals(6, blocks.size)
        assertEquals("![left s](att:$id)", Md.embedLine(id, MdAlign.START, MdSize.S))
    }

    @Test
    fun words() {
        assertEquals(4, Md.wordCount("Привет, мир! It's"))
    }

    @Test
    fun indentedLinesAreIndentedParagraphs() {
        // Two spaces or a tab make one level; lines on the same level join.
        val (blocks, lines) = Md.parseLines("top\n  inner\n  more\n\tdeeper\n    two\nback")
        assertEquals(
            listOf("top" to 0, "inner\nmore\ndeeper" to 1, "two" to 2, "back" to 0),
            blocks.map { (it as MdBlock.Paragraph).text to it.indent },
        )
        assertEquals(listOf(0, 1, 4, 5), lines)
    }

    @Test
    fun lineEnds() {
        assertEquals(3, lineEnd("abc\ndef", 0))
        assertEquals(7, lineEnd("abc\ndef", 1))
        assertEquals(7, lineEnd("abc\ndef", 5))
    }
}

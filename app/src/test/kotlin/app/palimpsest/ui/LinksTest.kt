package app.palimpsest.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class LinksTest {
    private val a = "a".repeat(32)
    private val f = "f".repeat(32)

    @Test
    fun targetsAreNotesAndFoldersInOrderWithoutRepeats() {
        val text = "see [A](note:$a), then [F](folder:$f) and [A again](note:$a); [x](https://e.org)"
        assertEquals(listOf(a, f), Links.targets(text))
    }

    @Test
    fun appendPutsTheLinkOnItsOwnLineAndCleansTheLabel() {
        assertEquals("[F](folder:$f)", Links.append("", "F", true, f))
        assertEquals("text\n\n[a b](note:$a)", Links.append("text\n\n", "a]\nb", false, a))
    }

    @Test
    fun removeDropsALineOfItsOwnAndKeepsWordsInText() {
        val text = "one [A](note:$a) two\n\n[F](folder:$f)\n\nend"
        assertEquals("one A two\n\n[F](folder:$f)\n\nend", Links.remove(text, a))
        assertEquals("one [A](note:$a) two\n\nend", Links.remove(text, f))
    }

    @Test
    fun folderLinksBecomeWordsForExport() {
        assertEquals("in Work and [A](note:$a)", Links.unlinkFolders("in [Work](folder:$f) and [A](note:$a)"))
    }
}

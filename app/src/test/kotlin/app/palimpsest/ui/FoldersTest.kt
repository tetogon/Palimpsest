package app.palimpsest.ui

import app.palimpsest.ffi.Folder
import org.junit.Assert.assertEquals
import org.junit.Test

class FoldersTest {
    private fun f(id: String, parent: String?, depth: Int) = Folder(id, id.uppercase(), parent, depth.toUInt(), 0u, "")

    // The tree as the core lists it, depth first: a { b { c }, d }, e { g }
    private val tree = listOf(
        f("a", null, 0), f("b", "a", 1), f("c", "b", 2), f("d", "a", 1),
        f("e", null, 0), f("g", "e", 1),
    )

    @Test
    fun subtreeIsTheFolderAndEverythingBelowIt() {
        assertEquals(setOf("a", "b", "c", "d"), tree.subtree("a"))
        assertEquals(setOf("b", "c"), tree.subtree("b"))
        assertEquals(setOf("d"), tree.subtree("d"))
        assertEquals(setOf("e", "g"), tree.subtree("e"))
        assertEquals(setOf("g"), tree.subtree("g"))
        assertEquals(emptySet<String>(), tree.subtree("x"))
    }

    @Test
    fun pathGoesFromTheTopDown() {
        assertEquals(listOf("a", "b", "c"), tree.path("c").map { it.folderId })
        assertEquals(listOf("e"), tree.path("e").map { it.folderId })
        assertEquals(emptyList<String>(), tree.path(null).map { it.folderId })
    }
}

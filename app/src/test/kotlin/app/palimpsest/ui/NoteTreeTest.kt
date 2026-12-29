package app.palimpsest.ui

import app.palimpsest.AppSettings
import app.palimpsest.ffi.EntryKind
import app.palimpsest.ffi.EntrySummary
import app.palimpsest.ffi.Folder
import org.junit.Assert.assertEquals
import org.junit.Test

class NoteTreeTest {
    private fun f(id: String, parent: String?, depth: Int) = Folder(id, id.uppercase(), parent, depth.toUInt(), 0u, "")

    private fun n(id: String, folder: String?, pinned: Boolean = false, trashed: Long? = null, kind: EntryKind = EntryKind.NOTE) = EntrySummary(
        entryId = id, kind = kind, title = id, preview = "", diaryDate = null, createdMs = 0, updatedMs = 0,
        done = false, hasConflict = false, folderId = folder, color = 0, pinned = pinned, trashedMs = trashed,
        attachments = emptyList(), tags = emptyList(), snippet = null, dueDate = null, repeat = null,
        readOnly = false, burnAtMs = null, burnOnRead = false, doing = false, checksDone = 0u, checksTotal = 0u,
    )

    // a { b { n3 }, n2 }, c {}, n1, n0 (pinned), lost (its folder is gone)
    private val ui = UiState(
        section = EntryKind.NOTE,
        folders = listOf(f("a", null, 0), f("b", "a", 1), f("c", null, 0)),
        entries = listOf(
            n("n1", null), n("n0", null, pinned = true), n("n2", "a"), n("n3", "b"), n("lost", "gone"),
            n("bin", "a", trashed = 1), n("todo", null, kind = EntryKind.TODO),
        ),
        appSettings = AppSettings.Values(notesTree = true, sort = AppSettings.SortOrder.TITLE),
    )

    private fun UiState.shown() = treeRows().map {
        when (it) {
            is TreeRow.Dir -> "${it.depth}/${it.folder.folderId}" + if (it.open) "+" else ""
            is TreeRow.Note -> "${it.depth}:${it.entry.entryId}"
        }
    }

    @Test
    fun closedFoldersHideWhatIsInThem() {
        assertEquals(listOf("0/a", "0/c", "0:n0", "0:lost", "0:n1"), ui.shown())
        assertEquals(
            listOf("0/a+", "1/b+", "2:n3", "1:n2", "0/c", "0:n0", "0:lost", "0:n1"),
            ui.copy(openFolders = setOf("a", "b")).shown(),
        )
        // Open, but in a closed one.
        assertEquals(ui.shown(), ui.copy(openFolders = setOf("b")).shown())
    }

    @Test
    fun selectAllTakesOnlyWhatIsInSight() {
        assertEquals(listOf("n0", "lost", "n1"), ui.visible().map { it.entryId })
        assertEquals(listOf("n2", "n0", "lost", "n1"), ui.copy(openFolders = setOf("a")).visible().map { it.entryId })
    }

    @Test
    fun closingAFolderLetsGoOfWhatWasInIt() {
        val open = ui.toggleFolder("a").toggleFolder("b")
        assertEquals("b", open.folderFilter)
        val closed = open.copy(selection = setOf("n1", "n2", "n3")).toggleFolder("a")
        assertEquals(null, closed.folderFilter)
        assertEquals(setOf("n1"), closed.selection)
        // One level: the parent takes over.
        assertEquals("a", open.toggleFolder("b").folderFilter)
        // Elsewhere: the current folder stays.
        assertEquals("c", open.copy(folderFilter = "c").toggleFolder("a").folderFilter)
    }
}

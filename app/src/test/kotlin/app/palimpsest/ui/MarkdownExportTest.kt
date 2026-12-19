package app.palimpsest.ui

import app.palimpsest.ffi.EntryDetail
import app.palimpsest.ffi.EntryKind
import app.palimpsest.ffi.Folder
import app.palimpsest.ffi.Repeat
import app.palimpsest.ffi.RepeatUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MarkdownExportTest {
    private val photo = "a".repeat(32)

    private fun entry(id: String, kind: EntryKind, title: String, body: String, folder: String? = null, day: Int? = null) = EntryDetail(
        entryId = id, kind = kind, title = title, body = body, diaryDate = day, createdMs = 0, updatedMs = 0,
        done = false, folderId = folder, color = 0, pinned = false, trashedMs = null, attachments = emptyList(),
        tags = listOf("work"), conflictBody = null, dueDate = null, repeat = null,
        readOnly = false, burnAtMs = null, burnOnRead = false, doing = false,
    )

    @Test
    fun pathsAreUniqueAndSafe() {
        val folders = mapOf("f" to listOf("Work/Plans"))
        val entries = listOf(
            entry("1", EntryKind.NOTE, "Plan: Q1?", "", folder = "f"),
            entry("2", EntryKind.NOTE, "plan  q1", "", folder = "f"),
            entry("3", EntryKind.DIARY, "", "**Dear** diary", day = 20_000),
            entry("4", EntryKind.TODO, "", ""),
        )
        val paths = MarkdownExport.paths(entries, folders)
        assertEquals("Notes/Work Plans/Plan Q1.md", paths["1"])
        assertEquals("Notes/Work Plans/plan q1 (2).md", paths["2"])
        assertEquals("Diary/2024-10-04 Dear diary.md", paths["3"])
        assertEquals("To-do/untitled.md", paths["4"])
    }

    @Test
    fun linksPointAtTheExportedFiles() {
        val note = entry("1", EntryKind.NOTE, "Ideas", "see [other](note:2)\n![left s](att:$photo)", folder = "f")
        val paths = mapOf("1" to "Notes/Work/Ideas.md", "2" to "Notes/Big plan.md")
        val md = MarkdownExport.markdown(note, mapOf("f" to listOf("Work")), "../../", mapOf(photo to "attachments/$photo.jpg"), paths)
        assertTrue(md, md.startsWith("---\ntitle: \"Ideas\"\nkind: note\n"))
        assertTrue(md, "folder: \"Work\"" in md && "tags: [\"work\"]" in md)
        assertTrue(md, "[other](../../Notes/Big%20plan.md)" in md)
        assertTrue(md, "![left s](../../attachments/$photo.jpg)" in md)
    }

    @Test
    fun nestedFoldersKeepTheirTree() {
        val folders = MarkdownExport.folderPaths(
            listOf(
                Folder("a", "Work", null, 0u, 0u, ""),
                Folder("b", "Plans", "a", 1u, 0u, ""),
            ),
        )
        assertEquals(listOf("Work", "Plans"), folders["b"])
        val paths = MarkdownExport.paths(listOf(entry("1", EntryKind.NOTE, "Q1", "", folder = "b")), folders)
        assertEquals("Notes/Work/Plans/Q1.md", paths["1"])
        val md = MarkdownExport.markdown(entry("1", EntryKind.NOTE, "Q1", "", folder = "b"), folders, "", emptyMap(), paths)
        assertTrue(md, "folder: \"Plans\"" in md && "folders: [\"Work\", \"Plans\"]" in md)
    }

    @Test
    fun todosKeepDueDateAndRule() {
        val todo = entry("1", EntryKind.TODO, "Gym", "").copy(
            dueDate = 20_000,
            repeat = Repeat(RepeatUnit.WEEK, 2u, 0b101.toUByte(), 0u),
        )
        val md = MarkdownExport.markdown(todo, emptyMap(), "", emptyMap(), emptyMap())
        assertTrue(md, "due: 2024-10-04" in md)
        assertTrue(md, "repeat:\n  unit: week\n  every: 2\n  weekdays: [mon, wed]\n" in md)
        assertEquals("pdf", MarkdownExport.extension("application/octet-stream", "scan.PDF"))
        assertEquals("mp4", MarkdownExport.extension("video/mp4", "weird name"))
    }
}

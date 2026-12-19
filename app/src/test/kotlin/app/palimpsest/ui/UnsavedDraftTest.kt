package app.palimpsest.ui

import app.palimpsest.ffi.EntryKind
import app.palimpsest.ffi.Repeat
import app.palimpsest.ffi.RepeatUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class UnsavedDraftTest {
    @Test
    fun aDraftComesBackAsItWas() {
        val d = Draft(
            entryId = "abc", kind = EntryKind.TODO, title = "Gym", body = "лёгкий день\n".repeat(20_000), savedTitle = "", savedBody = "",
            done = false, diaryDate = null, folderId = "f", color = 3, pinned = true, tags = listOf("a", "b c"),
            conflictBody = "theirs", dueDate = 20_000, repeat = Repeat(RepeatUnit.WEEK, 2u, 5u, 0u),
        )
        val back = UnsavedDraft.decode(UnsavedDraft.encode(d))!!
        assertEquals(d.copy(token = back.token), back)
    }

    @Test
    fun otherBytesGiveNothing() {
        assertNull(UnsavedDraft.decode(byteArrayOf(9, 1, 2)))
        assertNull(UnsavedDraft.decode(ByteArray(0)))
    }
}

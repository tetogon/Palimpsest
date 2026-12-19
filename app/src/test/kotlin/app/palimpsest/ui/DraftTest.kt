package app.palimpsest.ui

import app.palimpsest.ffi.EntryDetail
import app.palimpsest.ffi.EntryKind
import app.palimpsest.ffi.Repeat
import app.palimpsest.ffi.RepeatUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

class DraftTest {
    private fun stored(title: String = "t", body: String = "b", folder: String? = null, tags: List<String> = emptyList(), pinned: Boolean = false) = EntryDetail(
        entryId = "e", kind = EntryKind.NOTE, title = title, body = body, diaryDate = null, createdMs = 0, updatedMs = 0,
        done = false, folderId = folder, color = 0, pinned = pinned, trashedMs = null, attachments = emptyList(),
        tags = tags, conflictBody = null, dueDate = null, repeat = null,
        readOnly = false, burnAtMs = null, burnOnRead = false, doing = false,
    )

    private fun opened(e: EntryDetail) = Draft(
        entryId = e.entryId, kind = e.kind, title = e.title, body = e.body, savedTitle = e.title, savedBody = e.body,
        folderId = e.folderId, pinned = e.pinned, tags = e.tags, base = Meta.of(e),
    )

    @Test
    fun syncedSettingsComeInAndLocalOnesStay() {
        val d = opened(stored()).copy(pinned = true)
        val r = d.rebase(stored(folder = "f", tags = listOf("work")))
        assertEquals("f", r.folderId)
        assertEquals(listOf("work"), r.tags)
        assertEquals(true, r.pinned)
        // Only the pin is left to write.
        assertEquals(r.meta.copy(pinned = false), r.base)
    }

    @Test
    fun aSavedRuleTakesItsStoredFormSoTheNextMoveReanchorsIt() {
        val friday = 20_000 // 2024-10-04
        val weekly = Repeat(RepeatUnit.WEEK, 1u, 0u, 0u)
        val e = stored().copy(kind = EntryKind.TODO, dueDate = friday, repeat = Repeat(RepeatUnit.WEEK, 1u, (1 shl 4).toUByte(), 0u))
        val d = Draft("e", EntryKind.TODO, "t", "b", "t", "b", dueDate = friday, repeat = weekly)
        val saved = d.afterSave(d, "e", e)
        assertEquals(e.repeat, saved.repeat)
        assertFalse(saved.metaDirty)
        // Moved to Monday: the rule no longer names Friday, so it differs from the stored one.
        val moved = saved.copy(dueDate = friday + 3, repeat = reanchor(saved.repeat!!, saved.dueDate))
        assertEquals(weekly, moved.repeat)
        assert(moved.metaDirty && moved.repeat != moved.base.repeat)
    }

    @Test
    fun anOfferedVersionGoesBelowTheTextNotAway() {
        val d = opened(stored()).copy(body = "mine", conflictBody = "theirs").withConflict()
        assertEquals("mine\n\n———\n\ntheirs", d.body)
        assertNull(d.conflictBody)
        // Already taken in: nothing twice.
        assertEquals(d.body, d.copy(conflictBody = "theirs").withConflict().body)
    }

    @Test
    fun textTheCoreAddedOnSaveComesIntoTheDraft() {
        val saved = opened(stored()).copy(body = "mine")
        val stored = stored(body = "mine\n\n———\n\ntheirs")
        assertEquals(stored.body, saved.afterSave(saved, "e", stored).body)
        // Typed meanwhile: the added part still comes along, and the typing stays unsaved.
        val typing = saved.copy(body = "mine!").afterSave(saved, "e", stored)
        assertEquals("mine!\n\n———\n\ntheirs", typing.body)
        assert(typing.dirty)
    }

    @Test
    fun untouchedTextFollowsTheSync() {
        val r = opened(stored()).rebase(stored(body = "new"))
        assertEquals("new", r.body)
        assertFalse(r.dirty)
        assertNull(r.conflictBody)
    }

    @Test
    fun textChangedOnBothSidesKeepsOursAndOffersTheirs() {
        val r = opened(stored()).copy(body = "mine").rebase(stored(body = "theirs"))
        assertEquals("mine", r.body)
        assertEquals("theirs", r.conflictBody)
        assert(r.dirty)
        // Once dismissed, a second sync of the same version does not offer it again.
        assertNull(r.copy(conflictBody = null).rebase(stored(body = "theirs")).conflictBody)
    }
}

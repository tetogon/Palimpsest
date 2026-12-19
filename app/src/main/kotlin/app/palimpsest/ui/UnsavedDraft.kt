package app.palimpsest.ui

import app.palimpsest.ffi.EntryKind
import app.palimpsest.ffi.Repeat
import app.palimpsest.ffi.RepeatUnit
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream

/**
 * A draft as bytes, to be sealed under the vault's key when a lock comes and it cannot be saved
 * (see VaultRepository.sealedDraft). Text and settings only: attachments are in the entry
 * already. Never written anywhere in this form.
 */
object UnsavedDraft {
    private const val VERSION = 2

    fun encode(d: Draft): ByteArray {
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { o ->
            o.writeByte(VERSION)
            o.text(d.entryId)
            o.writeUTF(d.kind.name)
            o.text(d.title)
            o.text(d.body)
            o.writeBoolean(d.done)
            o.int(d.diaryDate)
            o.text(d.folderId)
            o.writeInt(d.color)
            o.writeBoolean(d.pinned)
            o.writeInt(d.tags.size)
            d.tags.forEach { o.text(it) }
            o.int(d.dueDate)
            o.writeBoolean(d.repeat != null)
            d.repeat?.let { r ->
                o.writeUTF(r.unit.name)
                o.writeInt(r.every.toInt())
                o.writeByte(r.weekdays.toInt())
                o.writeByte(r.day.toInt())
            }
            o.text(d.conflictBody)
            o.writeBoolean(d.readOnly)
            o.writeBoolean(d.burnAtMs != null)
            d.burnAtMs?.let(o::writeLong)
            o.writeBoolean(d.burnOnRead)
        }
        return bytes.toByteArray()
    }

    /** Null for bytes of another version or damaged ones. */
    fun decode(bytes: ByteArray): Draft? = runCatching {
        DataInputStream(ByteArrayInputStream(bytes)).use { i ->
            if (i.readUnsignedByte() != VERSION) return null
            val entryId = i.text()
            val kind = EntryKind.valueOf(i.readUTF())
            val title = i.text().orEmpty()
            val body = i.text().orEmpty()
            val done = i.readBoolean()
            val diaryDate = i.int()
            val folderId = i.text()
            val color = i.readInt()
            val pinned = i.readBoolean()
            val tags = List(i.readInt()) { i.text().orEmpty() }
            val dueDate = i.int()
            val repeat = if (i.readBoolean()) {
                Repeat(RepeatUnit.valueOf(i.readUTF()), i.readInt().toUInt(), i.readUnsignedByte().toUByte(), i.readUnsignedByte().toUByte())
            } else {
                null
            }
            val conflictBody = i.text()
            val readOnly = i.readBoolean()
            val burnAtMs = if (i.readBoolean()) i.readLong() else null
            val burnOnRead = i.readBoolean()
            Draft(
                entryId = entryId, kind = kind, title = title, body = body, savedTitle = "", savedBody = "",
                done = done, diaryDate = diaryDate, folderId = folderId, color = color, pinned = pinned,
                tags = tags, conflictBody = conflictBody, dueDate = dueDate, repeat = repeat,
                readOnly = readOnly, burnAtMs = burnAtMs, burnOnRead = burnOnRead,
            )
        }
    }.getOrNull()

    private fun DataOutputStream.text(s: String?) {
        if (s == null) return writeInt(-1)
        val b = s.toByteArray(Charsets.UTF_8)
        writeInt(b.size)
        write(b)
        b.fill(0)
    }

    private fun DataInputStream.text(): String? {
        val n = readInt()
        if (n < 0) return null
        val b = ByteArray(n)
        readFully(b)
        return String(b, Charsets.UTF_8).also { b.fill(0) }
    }

    private fun DataOutputStream.int(v: Int?) {
        writeBoolean(v != null)
        if (v != null) writeInt(v)
    }

    private fun DataInputStream.int(): Int? = if (readBoolean()) readInt() else null
}

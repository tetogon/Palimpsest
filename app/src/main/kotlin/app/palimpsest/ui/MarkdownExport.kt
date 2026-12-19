package app.palimpsest.ui

import app.palimpsest.ffi.EntryDetail
import app.palimpsest.ffi.EntryKind
import app.palimpsest.ffi.Folder
import app.palimpsest.ffi.Repeat
import app.palimpsest.ffi.RepeatUnit
import app.palimpsest.ffi.Session
import java.io.OutputStream
import java.net.URLEncoder
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * One vault as plain Markdown, for leaving the app or reading the entries elsewhere: a ZIP of
 * `Notes/<folder>/…`, `Diary/…` and `To-do/…` files with YAML front matter, and the
 * attachments in `attachments/`. Photos placed in the text and links between entries point at
 * those files. Written straight into the stream: no plaintext file in the app's storage
 * (spec: nothing unencrypted on disk). Entries in the trash stay behind.
 */
object MarkdownExport {
    fun write(session: Session, out: OutputStream) {
        val folders = folderPaths(session.folders())
        val entries = session.entries().filter { it.trashedMs == null }.mapNotNull { session.entry(it.entryId) }
        val paths = paths(entries, folders)
        ZipOutputStream(out).use { zip ->
            val attachments = mutableMapOf<String, String>()
            for (e in entries) {
                for (a in e.attachments) attachments[a.attachmentId] = "attachments/${a.attachmentId}.${extension(a.mime, a.name)}"
            }
            for (e in entries) {
                val path = paths.getValue(e.entryId)
                val up = "../".repeat(path.count { it == '/' })
                zip.putNextEntry(ZipEntry(path))
                zip.write(markdown(e, folders, up, attachments, paths).toByteArray())
                zip.closeEntry()
            }
            for ((id, path) in attachments) {
                zip.putNextEntry(ZipEntry(path))
                zip.write(session.attachmentData(id))
                zip.closeEntry()
            }
        }
    }

    /** Each folder's names from the top down to it. */
    internal fun folderPaths(folders: List<Folder>): Map<String, List<String>> {
        val byId = folders.associateBy { it.folderId }
        return folders.associate { f ->
            val chain = mutableListOf<String>()
            var at: Folder? = f
            val seen = mutableSetOf<String>()
            while (at != null && seen.add(at.folderId)) {
                chain.add(0, at.name)
                at = at.parentId?.let(byId::get)
            }
            f.folderId to chain
        }
    }

    /** A unique path per entry: section, folders for notes, date first for the diary. */
    internal fun paths(entries: List<EntryDetail>, folders: Map<String, List<String>>): Map<String, String> {
        val taken = mutableSetOf<String>()
        return entries.associate { e ->
            val dir = when (e.kind) {
                EntryKind.NOTE -> "Notes" + e.folderId?.let { folders[it] }.orEmpty().joinToString("") { "/" + fileName(it).ifBlank { "untitled" } }
                EntryKind.DIARY -> "Diary"
                EntryKind.TODO -> "To-do"
            }
            val title = fileName(previewPlain(e.title).ifBlank { e.body.lineSequence().firstOrNull { it.isNotBlank() }.orEmpty().let(::previewPlain) })
                .ifBlank { "untitled" }
            val base = if (e.kind == EntryKind.DIARY) "${day(e)} $title" else title
            var path = "$dir/$base.md"
            var n = 2
            while (!taken.add(path.lowercase())) path = "$dir/$base (${n++}).md"
            e.entryId to path
        }
    }

    internal fun markdown(
        e: EntryDetail,
        folders: Map<String, List<String>>,
        up: String,
        attachments: Map<String, String>,
        paths: Map<String, String>,
    ): String = buildString {
        appendLine("---")
        appendLine("title: ${quote(e.title)}")
        appendLine("kind: ${e.kind.name.lowercase()}")
        if (e.kind == EntryKind.DIARY) appendLine("date: ${day(e)}")
        appendLine("created: ${Instant.ofEpochMilli(e.createdMs)}")
        appendLine("updated: ${Instant.ofEpochMilli(e.updatedMs)}")
        e.folderId?.let { folders[it] }?.takeIf { it.isNotEmpty() }?.let { chain ->
            appendLine("folder: ${quote(chain.last())}")
            if (chain.size > 1) appendLine("folders: [${chain.joinToString(", ") { quote(it) }}]")
        }
        if (e.tags.isNotEmpty()) appendLine("tags: [${e.tags.joinToString(", ") { quote(it) }}]")
        if (e.kind == EntryKind.TODO) {
            appendLine("done: ${e.done}")
            e.dueDate?.let { appendLine("due: ${LocalDate.ofEpochDay(it.toLong())}") }
            if (e.dueDate != null) e.repeat?.let { append(repeat(it)) }
        }
        if (e.pinned) appendLine("pinned: true")
        if (e.color != 0) appendLine("color: ${e.color}")
        appendLine("---")
        appendLine()
        var body = e.body
        for ((id, path) in attachments) body = body.replace("](att:$id)", "](${link(up + path)})")
        for ((id, path) in paths) body = body.replace("](note:$id)", "](${link(up + path)})")
        body = Links.unlinkFolders(body)
        append(body)
        if (!body.endsWith("\n")) appendLine()
        e.conflictBody?.let {
            appendLine()
            appendLine("<!-- A concurrent version of this entry: -->")
            appendLine()
            append(it)
            if (!it.endsWith("\n")) appendLine()
        }
    }

    private fun day(e: EntryDetail): String =
        e.diaryDate?.let { LocalDate.ofEpochDay(it.toLong()) }?.toString()
            ?: Instant.ofEpochMilli(e.createdMs).atZone(ZoneId.systemDefault()).toLocalDate().toString()

    /** Safe on every desktop system, at most 80 characters. */
    internal fun fileName(s: String) =
        s.replace(Regex("""[\\/:*?"<>|\u0000-\u001f]"""), " ").replace(Regex("""\s+"""), " ").trim().trimEnd('.').take(80).trim()

    /** The rule as front matter: unit, every, and the weekdays or day of the month it names. */
    internal fun repeat(r: Repeat): String = buildString {
        appendLine("repeat:")
        appendLine("  unit: ${r.unit.name.lowercase()}")
        appendLine("  every: ${r.every}")
        val days = r.weekdays.toInt()
        if (r.unit == RepeatUnit.WEEK && days != 0) {
            appendLine("  weekdays: [${WEEKDAYS.filterIndexed { i, _ -> days and (1 shl i) != 0 }.joinToString(", ")}]")
        }
        if ((r.unit == RepeatUnit.MONTH || r.unit == RepeatUnit.YEAR) && r.day.toInt() != 0) appendLine("  day: ${r.day}")
    }

    private val WEEKDAYS = listOf("mon", "tue", "wed", "thu", "fri", "sat", "sun")

    /** The attached file's own extension when it has a safe one, else one for its type. */
    internal fun extension(mime: String, name: String = ""): String {
        val own = name.substringAfterLast('.', "").lowercase()
        if (own.isNotEmpty() && own.length <= 8 && own.all { it in 'a'..'z' || it in '0'..'9' }) return own
        return when (mime) {
            "image/jpeg" -> "jpg"
            "image/png" -> "png"
            "image/webp" -> "webp"
            "image/gif" -> "gif"
            "audio/aac" -> "aac"
            "audio/mp4", "audio/m4a" -> "m4a"
            "audio/mpeg" -> "mp3"
            "audio/ogg" -> "ogg"
            "video/mp4" -> "mp4"
            "video/webm" -> "webm"
            "application/pdf" -> "pdf"
            "text/plain" -> "txt"
            else -> "bin"
        }
    }

    /** Spaces and the like escaped, slashes kept, so Markdown viewers follow the link. */
    private fun link(path: String) = path.split('/').joinToString("/") { URLEncoder.encode(it, "UTF-8").replace("+", "%20") }

    private fun quote(s: String) = "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", " ") + "\""
}

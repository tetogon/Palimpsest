package app.palimpsest.ui

import app.palimpsest.AttachmentProvider
import app.palimpsest.FilePrep
import android.app.Application
import android.content.Context
import androidx.annotation.StringRes
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import app.palimpsest.AppSettings
import app.palimpsest.Biometrics
import app.palimpsest.PalimpsestApp
import app.palimpsest.R
import android.graphics.Bitmap
import android.content.Intent
import android.net.Uri
import android.webkit.MimeTypeMap
import android.provider.DocumentsContract
import android.os.SystemClock
import android.provider.OpenableColumns
import android.util.LruCache
import app.palimpsest.ImagePrep
import app.palimpsest.VoicePlayer
import app.palimpsest.ffi.ArmWipeResult
import app.palimpsest.ffi.AttachmentInfo
import kotlinx.coroutines.withContext
import app.palimpsest.ffi.ChangePasswordResult
import app.palimpsest.ffi.CoreException
import app.palimpsest.ffi.ImportResult
import app.palimpsest.ffi.MergeResult
import app.palimpsest.SyncFileProblem
import app.palimpsest.Themes
import app.palimpsest.VaultRepository
import app.palimpsest.ffi.EntryDetail
import app.palimpsest.ffi.EntryKind
import app.palimpsest.ffi.EntrySummary
import app.palimpsest.ffi.Folder
import app.palimpsest.ffi.TagCount
import app.palimpsest.ffi.PurgeMode
import app.palimpsest.ffi.Session
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

data class Draft(
    val entryId: String?,
    val kind: EntryKind,
    val title: String,
    val body: String,
    val savedTitle: String,
    val savedBody: String,
    val done: Boolean = false,
    val diaryDate: Int? = null,
    val updatedMs: Long? = null,
    val folderId: String? = null,
    val color: Int = 0,
    val pinned: Boolean = false,
    val attachments: List<AttachmentInfo> = emptyList(),
    val tags: List<String> = emptyList(),
    /** Body of a concurrent version, offered for merging (spec §7.1). */
    val conflictBody: String? = null,
    /** To-dos: days since 1970-01-01. */
    val dueDate: Int? = null,
    val repeat: app.palimpsest.ffi.Repeat? = null,
    /** The settings below the text as stored: only those changed here are written back. */
    val base: Meta = Meta(),
    /** Tells this opening of the editor from any later one (work that outlives it checks). */
    val token: Long = Meta.nextToken(),
    /** Opens for reading only; set and cleared straight in the entry, not through saves. */
    val readOnly: Boolean = false,
    /** When the entry burns (unix ms), if it does. */
    val burnAtMs: Long? = null,
    val burnOnRead: Boolean = false,
    /**
     * Opened to be read once (or burnt on time while open): never saved, and the entry burns as
     * the editor closes or the vault locks. Until then it is whole, attachments too.
     */
    val burnt: Boolean = false,
) {
    val dirty get() = title != savedTitle || body != savedBody
    val empty get() = title.isBlank() && body.isBlank()
    val meta get() = Meta(done, diaryDate, folderId, color, pinned, tags, dueDate, repeat)
    val metaDirty get() = meta != base

    /**
     * After a sync brought in [e] (this entry as stored now): what was not changed here takes
     * the stored value; what was changed here stays. Text changed on both sides keeps this
     * side's and offers the other as a conflict, as for concurrent versions.
     */
    fun rebase(e: EntryDetail): Draft {
        val b = base
        fun <T> pick(mine: T, was: T, theirs: T) = if (mine == was) theirs else mine
        val clash = body != savedBody && e.body != savedBody && e.body != body
        return copy(
            title = pick(title, savedTitle, e.title),
            body = pick(body, savedBody, e.body),
            savedTitle = e.title,
            savedBody = e.body,
            done = pick(done, b.done, e.done),
            diaryDate = pick(diaryDate, b.diaryDate, e.diaryDate),
            folderId = pick(folderId, b.folderId, e.folderId),
            color = pick(color, b.color, e.color),
            pinned = pick(pinned, b.pinned, e.pinned),
            tags = pick(tags, b.tags, e.tags),
            dueDate = pick(dueDate, b.dueDate, e.dueDate),
            repeat = pick(repeat, b.repeat, e.repeat),
            base = Meta.of(e),
            attachments = e.attachments,
            updatedMs = e.updatedMs,
            readOnly = e.readOnly,
            burnAtMs = e.burnAtMs,
            burnOnRead = e.burnOnRead,
            conflictBody = (if (clash) e.body else null) ?: conflictBody ?: e.conflictBody?.takeIf { it != body },
        )
    }

    /**
     * After [saved] (a copy of this draft taken for the save) went into the entry, which now
     * reads [e]: the text of [saved] counts as saved, and each setting not changed meanwhile
     * takes its stored form (a repeat rule anchored to its date, tags tidied), so the next
     * change compares with what is really stored.
     */
    fun afterSave(saved: Draft, id: String, e: EntryDetail): Draft {
        fun <T> pick(now: T, then: T, stored: T) = if (now == then) stored else now
        // The core may have added another version's text (or taken it, for unchanged text).
        val added = if (e.body != saved.body && e.body.startsWith(saved.body)) e.body.removePrefix(saved.body) else null
        return copy(
            entryId = id,
            savedTitle = saved.title,
            body = when {
                body == saved.body -> e.body
                added != null -> body + added
                else -> body
            },
            savedBody = e.body,
            done = pick(done, saved.done, e.done),
            diaryDate = pick(diaryDate, saved.diaryDate, e.diaryDate),
            folderId = pick(folderId, saved.folderId, e.folderId),
            color = pick(color, saved.color, e.color),
            pinned = pick(pinned, saved.pinned, e.pinned),
            tags = pick(tags, saved.tags, e.tags),
            dueDate = pick(dueDate, saved.dueDate, e.dueDate),
            repeat = pick(repeat, saved.repeat, e.repeat),
            base = Meta.of(e),
            updatedMs = e.updatedMs,
            readOnly = e.readOnly,
            burnAtMs = e.burnAtMs,
            burnOnRead = e.burnOnRead,
        )
    }
}

/** [Draft.conflictBody] taken into the text below a separator, as the core would (spec §7.1). */
fun Draft.withConflict(): Draft {
    val other = conflictBody ?: return this
    val joined = when {
        other.isBlank() || body.contains(other) -> body
        body.isBlank() -> other
        else -> body.trimEnd() + "\n\n———\n\n" + other
    }
    return copy(body = joined, conflictBody = null)
}

/** Which draft work was started for, without its text: see [Draft.token]. */
data class DraftRef(val token: Long, val entryId: String?) {
    constructor(d: Draft) : this(d.token, d.entryId)
}

/** An entry's settings besides its text, as the editor holds them. */
data class Meta(
    val done: Boolean = false,
    val diaryDate: Int? = null,
    val folderId: String? = null,
    val color: Int = 0,
    val pinned: Boolean = false,
    val tags: List<String> = emptyList(),
    val dueDate: Int? = null,
    val repeat: app.palimpsest.ffi.Repeat? = null,
) {
    companion object {
        private val tokens = java.util.concurrent.atomic.AtomicLong()
        fun nextToken() = tokens.incrementAndGet()
        fun of(e: EntryDetail) = Meta(e.done, e.diaryDate, e.folderId, e.color, e.pinned, e.tags, e.dueDate, e.repeat)
    }
}

data class NextDue(val title: String, val day: Int)

/** [uri] of a copy to merge, or null for the sync file; [blocks] it would add. */
data class LargeMerge(val uri: Uri?, val blocks: UInt)

/** Where Back goes from an entry opened through a link. */
sealed interface Back {
    data class Entry(val id: String, val then: Back?) : Back
    /** The graph as it was left: what it was centred on, and where its own Back leads. */
    data class Graph(val focus: String? = null, val then: Back? = null) : Back
}

sealed interface Screen {
    data object Unlock : Screen
    data object CreateVault : Screen
    data object EntryList : Screen
    /**
     * [visit] tells apart two openings, also of the same entry (following a link). [back] is
     * where Back leads: the entry or the graph a link was followed from.
     */
    data class Editor(val draft: Draft, val visit: Long = Doc.key(), val back: Back? = null) : Screen
    /** [focus]: the entry it opens on, picked; [back]: where Back leads (the list if null). */
    data class Graph(val focus: String? = null, val back: Back? = null) : Screen
    data object Settings : Screen
    data object Trash : Screen

    /** App-wide settings; [returnTo] is the screen it was opened from. */
    data class AppPrefs(val returnTo: Screen) : Screen
}

data class UiState(
    val screen: Screen = Screen.Unlock,
    val busy: Boolean = false,
    @StringRes val error: Int? = null,
    /** Filled into [error] or [info] when the message has a placeholder. */
    val messageArg: String? = null,
    /** Confirmation of a successful settings action. */
    @StringRes val info: Int? = null,
    /** Titles and previews only: full bodies leave the Rust core one entry at a time. */
    val entries: List<EntrySummary> = emptyList(),
    val section: EntryKind = EntryKind.NOTE,
    /** Search runs inside the core; the list shows its matches. */
    val query: String = "",
    /** Entry ids picked by long press; non-empty means selection mode. */
    val selection: Set<String> = emptySet(),
    val folders: List<Folder> = emptyList(),
    val tags: List<TagCount> = emptyList(),
    /** Notes shown from this folder only; null = all notes. */
    val folderFilter: String? = null,
    /** Folders opened in the tree of notes. In memory only: folder ids stay in the vault. */
    val openFolders: Set<String> = emptySet(),
    /** While searching: results from this section only; null = every section. */
    val searchKind: EntryKind? = null,
    /** While searching: results from this folder and the folders in it only; null = anywhere. */
    val searchFolder: String? = null,
    /** Just moved to the trash; the snackbar offers to undo it. */
    val justTrashed: List<String> = emptyList(),
    /** An attachment is being processed and encrypted. */
    val attaching: Boolean = false,
    /** Voice note being played. */
    val playingId: String? = null,
    val wipeArmed: Boolean = false,
    /** Own PAD blocks that "reclaim space" would free. */
    val reclaimableBlocks: Int = 0,
    val purgeManual: Boolean = false,
    /** Display name of the document this vault syncs the container with; null when off. */
    val syncName: String? = null,
    /** A merge or a sync that would add more than the limit, waiting for the user's yes. */
    val largeMerge: LargeMerge? = null,
    /** A repeating to-do was ticked off in the list and moved to this day; shown once. */
    val nextDue: NextDue? = null,
    /** The sync document holds another container; offer to restore this phone from it. */
    val joinSync: Boolean = false,
    /** Blocks of replaced revisions waiting for "erase now" (manual mode). */
    val pendingPurgeBlocks: Int = 0,
    val appSettings: AppSettings.Values = AppSettings.Values(),
    /** Every live entry, whatever the search: for linking and the graph. */
    val allEntries: List<EntrySummary> = emptyList(),
    /** Links between entries; loaded with an entry and with the graph. */
    val links: List<app.palimpsest.ffi.NoteLink> = emptyList(),
    /** An exported vault is ready to be saved where the user picks. */
    val exportReady: Boolean = false,
    /** A photo being cropped before it is stored; decoded in memory only. */
    val cropping: Bitmap? = null,
    /** Earlier versions of the open entry's text, while that list is shown. */
    val history: List<app.palimpsest.ffi.Revision>? = null,
)

/** [id] and every folder below it. The list is the tree depth first, so they follow [id]. */
fun List<Folder>.subtree(id: String): Set<String> {
    val i = indexOfFirst { it.folderId == id }
    if (i < 0) return emptySet()
    val depth = this[i].depth
    val below = drop(i + 1).takeWhile { it.depth > depth }
    return setOf(id) + below.map { it.folderId }
}

/** The folders from the top down to [id], [id] last; empty for none. */
fun List<Folder>.path(id: String?): List<Folder> {
    val byId = associateBy { it.folderId }
    return generateSequence(id?.let(byId::get)) { f -> f.parentId?.let(byId::get) }.take(size).toList().asReversed()
}

/**
 * What the home screen shows: current section and folder, not trashed, sorted. In a folder,
 * only the notes right in it: its subfolders are shown as cards. In the tree, every note in
 * a folder that is open.
 */
fun UiState.visible(): List<EntrySummary> {
    if (query.isNotBlank()) return searchResults().sortedWith(order())
    if (section == EntryKind.NOTE && appSettings.notesTree) return treeRows().mapNotNull { (it as? TreeRow.Note)?.entry }
    val list = entries.filter {
        it.kind == section && it.trashedMs == null &&
            (section != EntryKind.NOTE || folderFilter == null || it.folderId == folderFilter)
    }
    return list.sortedWith(listOrder())
}

/** Pinned first, then as sorted. */
internal fun UiState.listOrder(): Comparator<EntrySummary> = compareByDescending<EntrySummary> { it.pinned }.then(order())

private fun UiState.order(): Comparator<EntrySummary> = when (appSettings.sort) {
    AppSettings.SortOrder.UPDATED -> compareByDescending { it.updatedMs }
    AppSettings.SortOrder.CREATED -> compareByDescending { it.createdMs }
    AppSettings.SortOrder.TITLE -> compareBy { it.title.ifBlank { previewPlain(it.preview) }.lowercase() }
}

/**
 * Matches of the search in its scope: [kind] (default: the chosen one, null = all) and the
 * chosen folder with its subfolders. Only notes are in folders, so a folder means notes.
 */
fun UiState.searchResults(kind: EntryKind? = searchKind): List<EntrySummary> {
    val inFolder = searchFolder?.let { folders.subtree(it) }
    return entries.filter {
        it.trashedMs == null && (kind == null || it.kind == kind) && (inFolder == null || it.folderId in inFolder)
    }
}

fun UiState.trashed(): List<EntrySummary> =
    entries.filter { it.trashedMs != null }.sortedByDescending { it.trashedMs }

private fun Application.settings() = (this as PalimpsestApp).settings

class AppViewModel(app: Application) : AndroidViewModel(app) {
    private val repo = (app as PalimpsestApp).repository
    private val settings = app.settings()
    private val biometrics = (app as PalimpsestApp).biometrics
    private val themes = (app as PalimpsestApp).themes
    private val _ui = MutableStateFlow(UiState(appSettings = settings.values.value))
    val ui: StateFlow<UiState> = _ui

    /** Decoded thumbnails by attachment id; cleared on lock. */
    private val thumbs = LruCache<String, Bitmap>(80)
    /** Larger copies for photos placed in the text, bounded by bytes. */
    private val embeds = object : LruCache<String, Bitmap>(32 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap) = value.byteCount
    }
    private val player = VoicePlayer()

    init {
        repo.beforeLock = { session ->
            burnOpen(session)
            _themeDraft.value?.let { css -> runCatching { sealedTheme = session.sealDraft(css.toByteArray()) } }
            try {
                saveDraft(session)
            } catch (e: Exception) {
                // The lock goes ahead regardless: what could not be saved waits, sealed.
                sealUnsaved(session)
            }
        }
        repo.onBackground = { session ->
            biometrics.cancel()
            session?.let(::autosave)
            autoSync(throttled = true)
        }
        viewModelScope.launch(Dispatchers.IO) {
            while (true) {
                delay(AUTOSAVE_MS)
                repo.session.value?.let { s ->
                    try {
                        autosave(s)
                    } catch (e: Exception) {
                        failSave(e)
                    }
                }
            }
        }
        // An entry opened to be read once burns when its editor goes, however it goes (back, a
        // link, the graph); [closeEditor] and the lock burn it first themselves.
        viewModelScope.launch(Dispatchers.IO) {
            var reading: String? = null
            _ui.map { s -> (s.screen as? Screen.Editor)?.draft?.takeIf { it.burnt }?.entryId }
                .distinctUntilChanged()
                .collect { now ->
                    val left = reading
                    reading = now
                    if (left != null) repo.session.value?.let { s -> runCatching { burnLeft(s, left) } }
                }
        }
        // Entries burn on time while the vault is open, not only at the next unlock.
        viewModelScope.launch(Dispatchers.IO) {
            while (true) {
                delay(BURN_CHECK_MS)
                repo.session.value?.let { s -> runCatching { if (burnDue(s)) refresh(s) } }
            }
        }
        // The session's last blocks (its end chaff) are written at lock: send them out then.
        repo.afterLock = { viewModelScope.launch(Dispatchers.IO) { autoSync() } }
        viewModelScope.launch(Dispatchers.IO) {
            _ui.update { it.copy(syncName = syncName()) }
            autoSync()
        }
        viewModelScope.launch(Dispatchers.IO) {
            repo.session.collect { session ->
                if (session == null) {
                    cropFor = null
                    saving = null
                    _themeDraft.value = null
                    withMain { player.stop() }
                    thumbs.evictAll()
                    embeds.evictAll()
                    _ui.value = UiState(appSettings = settings.values.value, syncName = syncName())
                } else {
                    showList(session)
                    restoreUnsaved(session)
                    sealedTheme?.let { sealed ->
                        runCatching { session.openDraft(sealed) }.getOrNull()?.let {
                            _themeDraft.value = it.decodeToString()
                            sealedTheme = null
                        }
                    }
                    autoSync()
                }
            }
        }
    }

    fun unlock(password: String, keyfile: ByteArray?) {
        if (password.isEmpty()) return fail(R.string.password_empty)
        work {
            if (!repo.unlock(password, keyfile)) slowFail(R.string.wrong_password)
        }
    }

    // ---- Fingerprint or face (spec §10.2) -----------------------------------------------------

    /** Whether a fingerprint opens some vault: the app does not know which. */
    val biometricsOn: StateFlow<Boolean> = biometrics.on

    fun biometricsSupport() = biometrics.support()

    /** [context]: the activity the system's prompt shows over. */
    fun unlockWithBiometrics(context: Context) {
        if (_ui.value.busy) return
        clearMessages()
        viewModelScope.launch {
            val (answer, key) = biometrics.open(context)
            if (key == null) return@launch biometricsMessage(answer)
            work {
                val opened = try { repo.unlockWith(key) } finally { key.fill(0) }
                if (!opened) {
                    biometrics.forget()
                    fail(R.string.bio_stale)
                }
            }
        }
    }

    fun enableBiometrics(context: Context) {
        viewModelScope.launch {
            val answer = biometrics.enable(context) { runCatching { repo.session.value?.quickKey() }.getOrNull() }
            if (answer == Biometrics.Answer.DONE) done(R.string.bio_enabled) else biometricsMessage(answer)
        }
    }

    fun disableBiometrics() = work {
        biometrics.forget()
        done(R.string.bio_disabled)
    }

    private fun biometricsMessage(answer: Biometrics.Answer) = when (answer) {
        Biometrics.Answer.NOT_SET_UP -> fail(R.string.bio_not_set_up)
        Biometrics.Answer.STALE -> fail(R.string.bio_stale)
        Biometrics.Answer.FAILED -> fail(R.string.bio_failed)
        Biometrics.Answer.DONE, Biometrics.Answer.CANCELLED -> Unit
    }

    fun openAppSettings() = _ui.update { it.copy(screen = Screen.AppPrefs(it.screen), error = null, info = null) }

    fun closeAppSettings() = _ui.update { state ->
        val screen = state.screen as? Screen.AppPrefs ?: return@update state
        // The vault may have been locked meanwhile; then go back to the unlock screen.
        val back = if (repo.session.value == null && screen.returnTo != Screen.CreateVault) Screen.Unlock else screen.returnTo
        state.copy(screen = back)
    }

    /** After a snackbar showed the current info or error. */
    fun clearMessages() = _ui.update { it.copy(info = null, error = null) }

    fun updateAppSettings(values: AppSettings.Values) {
        settings.update(values)
        _ui.update { it.copy(appSettings = values) }
    }

    /** What the app looks like now, and the fonts there are for it. */
    val theme: StateFlow<Themes.State> = themes.state

    /** A vault's theme left unsaved at a lock, sealed under its key: another vault never sees it. */
    @Volatile
    private var sealedTheme: ByteArray? = null

    /** The theme being changed, null when it is as saved. */
    private val _themeDraft = MutableStateFlow<String?>(null)
    val themeDraft: StateFlow<String?> = _themeDraft

    fun editTheme(css: String?) {
        _themeDraft.value = css
    }

    /** A theme from a file, into the editor only: it is used once it is saved there. */
    fun openTheme(uri: Uri) = work {
        val bytes = resolver.openInputStream(uri)?.use { input ->
            val buffer = ByteArray(ThemeCss.MAX_LENGTH + 1)
            var n = 0
            while (n < buffer.size) {
                val r = input.read(buffer, n, buffer.size - n)
                if (r < 0) break
                n += r
            }
            buffer.copyOf(n)
        } ?: error("no input")
        val css = bytes.decodeToString().removePrefix("\uFEFF")
        if (bytes.size > ThemeCss.MAX_LENGTH || '\u0000' in css || '\uFFFD' in css) fail(R.string.theme_bad_file) else editTheme(css)
    }

    /** [forVault] as it was when the page opened: a theme never lands elsewhere after a lock. */
    private fun themeTarget(forVault: Boolean): Session? = if (forVault) repo.session.value ?: error("locked") else null

    fun saveTheme(css: String, forVault: Boolean) = work {
        val session = themeTarget(forVault)
        if (session != null) themes.saveForVault(session, css) else setAppTheme(css)
        editTheme(null)
    }

    /**
     * Back to the app's standard look at once, whatever is saved or being changed: the theme seen
     * goes, be it the vault's own or, for a vault without one, the whole app's. [onDone] gets
     * the way to undo it.
     */
    fun standardTheme(forVault: Boolean, onDone: (undo: () -> Unit) -> Unit) = work {
        val session = themeTarget(forVault)
        val was = themes.state.value
        val changes = _themeDraft.value
        fun put(css: String) = if (session != null && was.own) themes.saveForVault(session, css) else setAppTheme(css)
        put("")
        editTheme(null)
        onDone {
            work {
                check(repo.session.value === session)
                put(was.css)
                editTheme(changes)
            }
        }
    }

    /** The vault goes with the whole app's theme again. */
    fun dropVaultTheme() = work {
        themes.saveForVault(themeTarget(true)!!, null)
        editTheme(null)
    }

    /** The unlock screen, and every vault without a theme of its own, get [css] as well. */
    fun useThemeEverywhere(css: String) = work {
        themes.fontsForApp(themeTarget(true)!!, css)
        setAppTheme(css)
        done(R.string.theme_everywhere_done)
    }

    private fun setAppTheme(css: String) {
        updateAppSettings(_ui.value.appSettings.copy(themeCss = css, customTheme = css.isNotBlank()))
        themes.refresh()
    }

    /** Every font of the vault, not only those in use. */
    fun loadFonts() {
        viewModelScope.launch(Dispatchers.IO) { runCatching { repo.session.value?.let { themes.load(it, all = true) } } }
    }

    /** [onAdded] gets the new font, to be used at once. */
    fun addFont(uri: Uri, forVault: Boolean, onAdded: (LoadedFont) -> Unit) = work {
        val session = themeTarget(forVault)
        if (session != null && !Fonts.fromMemory) return@work fail(R.string.theme_font_old_android)
        if (themes.state.value.fonts.count { (it.id != null) == forVault } >= MAX_FONTS) return@work fail(R.string.theme_font_many)
        val file = try { FilePrep.read(getApplication(), uri) } catch (_: FilePrep.TooLarge) { return@work fail(R.string.theme_font_large) }
        val font = try { themes.addFont(session, file.name, file.bytes) } finally { file.bytes.fill(0) }
        if (font == null) fail(R.string.theme_font_bad) else onAdded(font)
    }

    fun removeFont(font: LoadedFont) = work { themes.removeFont(repo.session.value, font) }

    fun exportTheme(uri: Uri, css: String) = work {
        resolver.openOutputStream(uri, "wt")?.use { it.write(css.toByteArray()) } ?: error("no output")
        done(R.string.theme_exported)
    }

    fun createVault(password: String, repeat: String, keyfile: ByteArray?) {
        when {
            password.isEmpty() -> fail(R.string.password_empty)
            password != repeat -> fail(R.string.passwords_differ)
            // "Taken" tells that the password opens a vault: as slow as a wrong password.
            else -> work { if (!repo.createVault(password, keyfile)) slowFail(R.string.password_taken) }
        }
    }

    fun showCreate() = _ui.update { it.copy(screen = Screen.CreateVault, error = null) }

    fun showUnlock() = _ui.update { it.copy(screen = Screen.Unlock, error = null) }

    fun lock() {
        viewModelScope.launch(Dispatchers.IO) { repo.lock() }
    }

    fun openEntry(id: String) = work {
        val session = repo.session.value ?: return@work
        open(session, id)
    }

    /** From a link in an entry or from the graph; Back returns there. */
    fun openLinked(id: String) = work {
        val session = repo.session.value ?: return@work
        val back = when (val s = _ui.value.screen) {
            is Screen.Editor -> s.draft.entryId?.let { Back.Entry(it, s.back) } ?: s.back
            is Screen.Graph -> Back.Graph(s.focus, s.back)
            else -> null
        }
        saveDraft(session)
        refresh(session)
        open(session, id, back)
    }

    fun openGraph() = work {
        val session = repo.session.value ?: return@work
        refresh(session)
        _ui.update { it.copy(screen = Screen.Graph(), links = session.noteLinks(), selection = emptySet()) }
    }

    /** From the entry being edited: the whole graph, on this entry; Back returns to it. */
    fun openGraphHere() {
        val token = draft()?.token ?: return
        openGraphHere(token)
    }

    private fun openGraphHere(token: Long) = work {
        withMain { stopVoice() }
        val session = repo.session.value ?: return@work
        saveDraft(session, only = token)
        val editor = (_ui.value.screen as? Screen.Editor)?.takeIf { it.draft.token == token } ?: return@work
        val id = editor.draft.entryId ?: return@work
        refresh(session)
        _ui.update { it.copy(screen = Screen.Graph(focus = id, back = Back.Entry(id, editor.back)), links = session.noteLinks()) }
    }

    fun closeGraph() = work {
        val session = repo.session.value ?: return@work
        val back = (_ui.value.screen as? Screen.Graph)?.back
        refresh(session)
        if (back is Back.Entry && session.entry(back.id) != null) open(session, back.id, back.then)
        else _ui.update { it.copy(screen = Screen.EntryList) }
    }

    /**
     * From the graph: links [fromId] to [toId] (at the end of its text), or, if the two are
     * already linked either way, removes the link.
     */
    fun toggleLink(fromId: String, toId: String) = quiet {
        val session = repo.session.value ?: return@quiet
        val links = _ui.value.links
        val forward = links.any { it.fromId == fromId && it.toId == toId }
        val backward = links.any { it.fromId == toId && it.toId == fromId }
        if (forward || backward) {
            if (forward) unlink(session, fromId, toId)
            if (backward) unlink(session, toId, fromId)
        } else {
            link(session, fromId, toId)
        }
        refresh(session)
        _ui.update { it.copy(links = session.noteLinks()) }
    }

    /** From the links of the entry being edited: [fromId] (an entry or a folder) links to it. */
    fun linkHere(fromId: String) {
        val token = draft()?.token ?: return
        work {
            val session = repo.session.value ?: return@work
            saveDraft(session, only = token)
            val here = entryOf(token) ?: return@work
            if (fromId != here) link(session, fromId, here)
            refresh(session)
            _ui.update { it.copy(links = session.noteLinks()) }
        }
    }

    /** From the links of the entry being edited: [fromId] stops linking to it. */
    fun unlinkHere(fromId: String) {
        val here = draft()?.entryId ?: return
        unlink(fromId, here)
    }

    private fun unlink(fromId: String, here: String) = work {
        val session = repo.session.value ?: return@work
        unlink(session, fromId, here)
        refresh(session)
        _ui.update { it.copy(links = session.noteLinks()) }
    }

    /** How a link to [id] reads: the entry's title or the folder's name. */
    private fun linkLabel(id: String): String? {
        val s = _ui.value
        s.folders.firstOrNull { it.folderId == id }?.let { return it.name }
        val e = s.allEntries.firstOrNull { it.entryId == id } ?: return null
        return e.title.ifBlank { previewPlain(e.preview.lineSequence().firstOrNull().orEmpty()) }
    }

    /** Adds a link to [toId] at the end of [fromId]'s text; a folder keeps it in its own body. */
    private fun link(session: Session, fromId: String, toId: String) {
        val label = linkLabel(toId) ?: return
        val toFolder = _ui.value.folders.any { it.folderId == toId }
        val folder = session.folders().firstOrNull { it.folderId == fromId }
        if (folder != null) {
            session.setFolderBody(fromId, Links.append(folder.body, label, toFolder, toId))
        } else {
            val from = session.entry(fromId) ?: return
            session.save(fromId, from.kind, from.folderId, from.title, Links.append(from.body, label, toFolder, toId))
        }
    }

    /** A link alone on its line goes with the line; inside text it leaves its words. */
    private fun unlink(session: Session, fromId: String, toId: String) {
        val folder = session.folders().firstOrNull { it.folderId == fromId }
        if (folder != null) {
            val body = Links.remove(folder.body, toId)
            if (body != folder.body) session.setFolderBody(fromId, body)
            return
        }
        val e = session.entry(fromId) ?: return
        val body = Links.remove(e.body, toId)
        if (body != e.body) session.save(fromId, e.kind, e.folderId, e.title, body)
    }

    /** From a link or the graph: the notes section, in that folder. */
    fun openFolder(id: String) = work {
        withMain { stopVoice() }
        val session = repo.session.value ?: return@work
        saveDraft(session)
        _ui.update {
            it.copy(screen = Screen.EntryList, section = EntryKind.NOTE, folderFilter = id, query = "", selection = emptySet())
        }
        refresh(session)
    }

    private fun open(session: Session, id: String, back: Back? = null) {
        val e = session.entry(id) ?: return
        // Read once: it burns when this editor closes (see [burnLeft]), so its photos, voice
        // notes and files can still be opened meanwhile.
        val burnt = e.burnOnRead
        val draft = Draft(
            entryId = id, kind = e.kind, title = e.title, body = e.body, savedTitle = e.title, savedBody = e.body,
            done = e.done, diaryDate = e.diaryDate, updatedMs = e.updatedMs, folderId = e.folderId,
            color = e.color, pinned = e.pinned, attachments = e.attachments, tags = e.tags, conflictBody = e.conflictBody,
            dueDate = e.dueDate, repeat = e.repeat, base = Meta.of(e),
            readOnly = e.readOnly || burnt, burnAtMs = e.burnAtMs, burnOnRead = e.burnOnRead, burnt = burnt,
        )
        _ui.update { it.copy(screen = Screen.Editor(draft, back = back), links = session.noteLinks(), history = null) }
    }

    /** A new note lands in the folder being viewed; a diary entry on [day] (default today). */
    fun newEntry(kind: EntryKind, day: java.time.LocalDate? = null) = _ui.update {
        val today = if (kind == EntryKind.DIARY) (day ?: java.time.LocalDate.now()).toEpochDay().toInt() else null
        val folder = if (kind == EntryKind.NOTE) it.folderFilter else null
        it.copy(screen = Screen.Editor(Draft(null, kind, "", "", "", "", diaryDate = today, folderId = folder)))
    }

    fun setSection(kind: EntryKind) = _ui.update {
        it.copy(section = kind, selection = emptySet(), searchKind = if (it.query.isNotBlank()) kind else it.searchKind)
    }

    /** Search scope: one section or all (null); a section also becomes the one shown after. */
    fun setSearchKind(kind: EntryKind?) = _ui.update {
        it.copy(searchKind = kind, section = kind ?: it.section, selection = emptySet())
    }

    /** Search scope: a folder with its subfolders, or anywhere (null). */
    fun setSearchFolder(folderId: String?) = _ui.update {
        it.copy(
            searchFolder = folderId, selection = emptySet(),
            searchKind = if (folderId != null) EntryKind.NOTE else it.searchKind,
            section = if (folderId != null) EntryKind.NOTE else it.section,
        )
    }

    fun setFolderFilter(folderId: String?) = _ui.update { it.copy(folderFilter = folderId, selection = emptySet()) }

    /** Cards or the tree; the folder being viewed is open in it. */
    fun setNotesTree(on: Boolean) {
        updateAppSettings(_ui.value.appSettings.copy(notesTree = on))
        _ui.update { it.copy(openFolders = it.openFolders + it.folders.path(it.folderFilter).map { f -> f.folderId }, selection = emptySet()) }
    }

    fun toggleTreeFolder(id: String) = _ui.update { it.toggleFolder(id) }

    /** New notes go to the top; what is open in the tree and selected stays so. */
    fun treeTop() = _ui.update { it.copy(folderFilter = null) }

    fun toggleSelect(id: String) = _ui.update {
        it.copy(selection = if (id in it.selection) it.selection - id else it.selection + id)
    }

    /** Everything visible in the current view (section, folder, search, or the trash). */
    fun selectAll() = _ui.update { s ->
        val visible = if (s.screen == Screen.Trash) s.trashed() else s.visible()
        s.copy(selection = visible.mapTo(HashSet()) { it.entryId })
    }

    fun clearSelection() = _ui.update { it.copy(selection = emptySet()) }

    private fun onSelection(action: (Session, List<String>) -> Unit) = quiet {
        val session = repo.session.value ?: return@quiet
        val ids = _ui.value.selection.toList()
        if (ids.isEmpty()) return@quiet
        action(session, ids)
        _ui.update { it.copy(selection = emptySet()) }
        refresh(session)
    }

    fun trashSelected() = onSelection { s, ids ->
        s.trash(ids)
        _ui.update { it.copy(justTrashed = ids) }
    }

    fun undoTrash() = quiet {
        val session = repo.session.value ?: return@quiet
        session.restore(_ui.value.justTrashed)
        _ui.update { it.copy(justTrashed = emptyList()) }
        refresh(session)
    }

    fun trashMessageShown() = _ui.update { it.copy(justTrashed = emptyList()) }

    /** Pins all if any selected note is unpinned, otherwise unpins all. */
    fun togglePinSelected() = onSelection { s, ids ->
        val anyUnpinned = _ui.value.entries.any { it.entryId in ids && !it.pinned }
        s.setPinned(ids, anyUnpinned)
    }

    fun colorSelected(color: Int) = onSelection { s, ids -> s.setColor(ids, color) }

    fun moveSelected(folderId: String?) = onSelection { s, ids -> s.moveToFolder(ids, folderId) }

    /** Dragged onto a folder (null: out of every folder); the selection is done with. */
    fun moveNotes(ids: List<String>, folderId: String?) = quiet {
        val session = repo.session.value ?: return@quiet
        session.moveToFolder(ids, folderId)
        _ui.update { it.copy(selection = emptySet()) }
        refresh(session)
    }

    fun restoreSelected() = onSelection { s, ids -> s.restore(ids) }

    /** Permanent; only offered in the trash. */
    fun deleteSelected() = onSelection { s, ids -> s.deleteMany(ids) }

    fun emptyTrash() = quiet {
        val session = repo.session.value ?: return@quiet
        session.emptyTrash()
        refresh(session)
    }

    fun openTrash() = _ui.update { it.copy(screen = Screen.Trash, selection = emptySet()) }

    fun closeTrash() = _ui.update { it.copy(screen = Screen.EntryList, selection = emptySet()) }

    fun createFolder(name: String) {
        if (name.isBlank()) return
        quiet {
            val session = repo.session.value ?: return@quiet
            val id = session.createFolder(name.trim(), _ui.value.folderFilter)
            _ui.update { it.copy(folderFilter = id) }
            refresh(session)
        }
    }

    /** A new top-level folder, and the entry being edited moved into it. */
    fun createFolderForDraft(name: String) {
        if (name.isBlank()) return
        val token = draft()?.token ?: return
        quiet {
            val session = repo.session.value ?: return@quiet
            val id = session.createFolder(name.trim(), null)
            refresh(session)
            // Into the draft it was made for, not one opened meanwhile.
            editDraft { if (it.token == token) it.copy(folderId = id) else it }
        }
    }

    /** A new folder where the list is, and the selected notes moved into it. */
    fun moveSelectedToNewFolder(name: String) {
        if (name.isBlank()) return
        onSelection { s, ids ->
            val id = s.createFolder(name.trim(), _ui.value.folderFilter)
            s.moveToFolder(ids, id)
        }
    }

    fun renameFolder(id: String, name: String) {
        if (name.isBlank()) return
        quiet {
            val session = repo.session.value ?: return@quiet
            session.renameFolder(id, name.trim())
            refresh(session)
        }
    }

    /** [ids]: folders that share one parent, in their new order. */
    fun reorderFolders(ids: List<String>) {
        quiet {
            val session = repo.session.value ?: return@quiet
            session.reorderFolders(ids)
            refresh(session)
        }
    }

    /** Moves a folder, with everything in it, into [parentId] (null: to the top). */
    fun moveFolder(id: String, parentId: String?) = quiet {
        val session = repo.session.value ?: return@quiet
        session.moveFolder(id, parentId)
        refresh(session)
    }

    /** Its notes and subfolders move one level up; so does the view if it was in there. */
    fun deleteFolder(id: String) = quiet {
        val session = repo.session.value ?: return@quiet
        val parent = _ui.value.folders.firstOrNull { it.folderId == id }?.parentId
        session.deleteFolder(id)
        _ui.update { if (it.folderFilter == id) it.copy(folderFilter = parent) else it }
        refresh(session)
    }

    fun setSort(sort: AppSettings.SortOrder) = updateAppSettings(_ui.value.appSettings.copy(sort = sort))

    fun setQuery(query: String) {
        repo.touch()
        _ui.update {
            // A new search looks everywhere, or in the folder being viewed and the ones in it.
            if (it.query.isBlank() && query.isNotBlank()) {
                val folder = if (it.section == EntryKind.NOTE) it.folderFilter else null
                it.copy(query = query, searchKind = if (folder != null) EntryKind.NOTE else null, searchFolder = folder, selection = emptySet())
            } else it.copy(query = query)
        }
        viewModelScope.launch(Dispatchers.IO) {
            val session = repo.session.value ?: return@launch
            val found = runCatching { session.search(query) }.getOrNull() ?: return@launch
            // Drop stale results if the user kept typing.
            _ui.update { if (it.query == query) it.copy(entries = found) else it }
        }
    }

    /** Tick from the list; `done` is the new state. */
    fun setDone(id: String, done: Boolean) = quiet {
        val session = repo.session.value ?: return@quiet
        if (done) {
            // A repeating one stays open, on its next day.
            val next = session.complete(id, today())
            if (next != null) {
                val title = _ui.value.entries.firstOrNull { it.entryId == id }?.title.orEmpty()
                _ui.update { it.copy(nextDue = NextDue(title, next)) }
            }
        } else {
            session.setDone(id, false)
        }
        refresh(session)
    }

    fun nextDueShown() = _ui.update { it.copy(nextDue = null) }

    /** A new date moves the series: what the rule took from the old date it takes from this one. */
    fun setDraftDue(day: Int?) = if (guarded()) Unit else editDraft { d -> d.copy(dueDate = day, repeat = if (day == null) null else d.repeat?.let { reanchor(it, d.dueDate) }) }

    /** [start]: the day the series starts; without one, a to-do without a date gets its first day from today. */
    fun setDraftRepeat(rule: app.palimpsest.ffi.Repeat?, start: Int? = null) = if (guarded()) Unit else editDraft { d ->
        d.copy(repeat = rule, dueDate = start ?: d.dueDate ?: rule?.let { firstDay(it, today()) })
    }

    /** [due]: the day the view shows (today, or the day picked in the calendar), if any. */
    fun quickAddTodo(text: String, due: Int? = null) {
        if (text.isBlank()) return
        quiet {
            val session = repo.session.value ?: return@quiet
            val id = session.save(null, EntryKind.TODO, null, text.trim(), "")
            if (due != null) session.setDue(listOf(id), due)
            refresh(session)
        }
    }

    /** A whole new to-do due on [due]. */
    fun newTask(due: Int?) = _ui.update {
        it.copy(screen = Screen.Editor(Draft(null, EntryKind.TODO, "", "", "", "", dueDate = due)))
    }

    /** Ticking a repeating to-do moves it to its next day instead; it stays open. */
    fun toggleDraftDone() {
        if (guarded()) return
        val d = draft() ?: return
        val rule = d.repeat
        val due = d.dueDate
        if (d.done || rule == null || due == null) return editDraft { it.copy(done = !it.done) }
        quiet {
            val session = repo.session.value ?: return@quiet
            saveDraft(session, only = d.token)
            val id = entryOf(d.token) ?: return@quiet
            val moved = session.complete(id, today())
            editDraftOf(id) {
                val due = moved ?: it.dueDate
                it.copy(dueDate = due, done = moved == null, base = it.base.copy(dueDate = due, done = moved == null))
            }
        }
    }

    // ---- Read only, burning, history --------------------------------------------------------

    /**
     * [block] on the open entry, saved first (a new one gets its id); then the draft takes the
     * entry's flags as stored. Nothing for an entry that burnt or was never written.
     */
    private fun onDraftEntry(block: (Session, String) -> Unit) {
        val d = draft() ?: return
        if (d.burnt) return
        quiet {
            val session = repo.session.value ?: return@quiet
            saveDraft(session, only = d.token)
            val id = entryOf(d.token) ?: return@quiet
            block(session, id)
            val e = session.entry(id) ?: return@quiet
            editDraftOf(id) { it.copy(readOnly = e.readOnly, burnAtMs = e.burnAtMs, burnOnRead = e.burnOnRead, updatedMs = e.updatedMs) }
        }
    }

    fun setDraftReadOnly(on: Boolean) = onDraftEntry { s, id -> s.setReadOnly(listOf(id), on) }

    /** [atMs]: when it burns (unix ms), or null; [onRead]: when next opened. */
    fun setDraftBurn(atMs: Long?, onRead: Boolean) = onDraftEntry { s, id ->
        s.setBurn(id, atMs, onRead)
        if (atMs != null && atMs <= System.currentTimeMillis()) burnDue(s)
    }

    fun openHistory() = onDraftEntry { s, id ->
        val h = s.history(id)
        val manual = s.purgeMode() == app.palimpsest.ffi.PurgeMode.MANUAL
        _ui.update { if ((it.screen as? Screen.Editor)?.draft?.entryId == id) it.copy(history = h, purgeManual = manual) else it }
    }

    fun closeHistory() = _ui.update { it.copy(history = null) }

    /** The text of [r] becomes the entry's text again; the current one goes into the history. */
    fun restoreRevision(r: app.palimpsest.ffi.Revision) = if (guarded()) Unit else onDraftEntry { s, id ->
        synchronized(saveLock) {
            s.restoreRevision(id, r.revisionId)
            s.entry(id)?.let { e -> editDraftOf(id) { it.rebase(e) } }
        }
        _ui.update { it.copy(history = null) }
    }

    /**
     * True, with a word to the user, if the open entry is protected from editing (or is being
     * read once): its text, links, dates, attachments and state stay as they are.
     */
    private fun guarded(): Boolean {
        val d = draft() ?: return false
        if (!d.readOnly && !d.burnt) return false
        fail(R.string.entry_read_only)
        return true
    }

    /** The open entry, if it was opened to be read once, burns now. */
    private fun burnOpen(session: Session) {
        val id = draft()?.takeIf { it.burnt }?.entryId ?: return
        burnLeft(session, id)
    }

    private fun burnLeft(session: Session, id: String) {
        val gone = synchronized(saveLock) { session.burn(listOf(id)) } > 0u
        if (gone) refresh(session)
    }

    /**
     * Burns what is due. If the open entry was among them, its editor goes too: a save of it
     * would bring it back.
     */
    private fun burnDue(session: Session): Boolean = synchronized(saveLock) {
        val burnt = session.burnDue(System.currentTimeMillis()) > 0u
        if (burnt) {
            val id = draft()?.entryId
            if (id != null && session.entry(id) == null) {
                editDraftOf(id) { it.copy(burnt = true) }
                _ui.update { it.copy(screen = Screen.EntryList, info = R.string.burnt_while_open, history = null) }
            }
        }
        burnt
    }

    // ---- Board -------------------------------------------------------------------------------

    /** A to-do onto a column of the board. Done ticks it off (a repeating one moves on). */
    fun moveTask(id: String, to: TaskColumn) = quiet {
        val session = repo.session.value ?: return@quiet
        val e = _ui.value.entries.firstOrNull { it.entryId == id } ?: return@quiet
        if (TaskColumn.of(e) == to) return@quiet
        when (to) {
            TaskColumn.TODO -> {
                if (e.doing) session.setDoing(listOf(id), false)
                if (e.done) session.setDone(id, false)
            }
            TaskColumn.DOING -> session.setDoing(listOf(id), true)
            TaskColumn.DONE -> {
                val next = session.complete(id, today())
                if (next != null) _ui.update { it.copy(nextDue = NextDue(e.title, next)) }
            }
        }
        refresh(session)
    }

    fun setTodoView(view: AppSettings.TodoView) = updateAppSettings(_ui.value.appSettings.copy(todoView = view))

    // ---- Tags -------------------------------------------------------------------------------

    fun addDraftTag(tag: String) = editDraft { d ->
        val t = tag.trim().removePrefix("#").trim()
        if (t.isEmpty() || d.tags.any { it.equals(t, ignoreCase = true) }) d else d.copy(tags = d.tags + t)
    }

    fun removeDraftTag(tag: String) = editDraft { it.copy(tags = it.tags - tag) }

    fun tagSelected(tag: String) = onSelection { s, ids -> s.addTag(ids, tag) }

    /** Everywhere; a search filtering by the old name follows the new one. */
    fun renameTag(old: String, new: String) {
        val clean = new.trim().removePrefix("#").trim()
        if (clean.isEmpty()) return
        quiet {
            val session = repo.session.value ?: return@quiet
            session.renameTag(old, clean)
            replaceTagInQuery(old, clean)
            refresh(session)
        }
    }

    fun deleteTag(tag: String) = quiet {
        val session = repo.session.value ?: return@quiet
        session.deleteTag(tag)
        replaceTagInQuery(tag, null)
        refresh(session)
    }

    private fun replaceTagInQuery(old: String, new: String?) {
        val words = _ui.value.query.split(' ').filter { it.isNotBlank() }
        val next = words.mapNotNull { if (it.equals("#$old", ignoreCase = true)) new?.let { n -> "#$n" } else it }.distinct()
        if (next != words) setQuery(next.joinToString(" "))
    }

    /** Adds "#tag" to the search, or removes it if it is already there. */
    fun toggleTagFilter(tag: String) {
        val token = "#$tag"
        val words = _ui.value.query.split(' ').filter { it.isNotBlank() }
        val next = if (words.any { it.equals(token, ignoreCase = true) }) {
            words.filterNot { it.equals(token, ignoreCase = true) }
        } else {
            words + token
        }
        setQuery(next.joinToString(" "))
    }

    fun reorderAttachments(order: List<String>) {
        if (guarded()) return
        editDraft { d -> d.copy(attachments = order.mapNotNull { id -> d.attachments.firstOrNull { it.attachmentId == id } }) }
        val id = draft()?.entryId ?: return
        quiet {
            val session = repo.session.value ?: return@quiet
            session.reorderAttachments(id, order)
            refresh(session)
        }
    }
    // ---- Attachments ------------------------------------------------------------------------

    suspend fun thumbnail(id: String): Bitmap? = withContext(Dispatchers.IO) {
        thumbs.get(id) ?: runCatching {
            repo.session.value?.thumbnailData(id)?.let(ImagePrep::decode)?.also { thumbs.put(id, it) }
        }.getOrNull()
    }

    /** A photo placed in the text, decoded at about screen width. */
    suspend fun embedImage(id: String): Bitmap? = withContext(Dispatchers.IO) {
        embeds.get(id) ?: runCatching {
            repo.session.value?.attachmentData(id)?.let { bytes ->
                ImagePrep.decode(bytes, EMBED_SIDE).also { bytes.fill(0) }
            }?.also { embeds.put(id, it) }
        }.getOrNull()
    }

    suspend fun fullImage(id: String): Bitmap? = withContext(Dispatchers.IO) {
        runCatching { repo.session.value?.attachmentData(id)?.let(ImagePrep::decode) }.getOrNull()
    }

    /**
     * Attachments need an entry to hang on: a new draft is saved first. [token] is the draft the
     * attachment was started from; null if that one is no longer open (and was never saved).
     */
    private fun ensureSaved(session: Session, token: Long): String? = synchronized(saveLock) {
        val d = draft()?.takeIf { it.token == token } ?: return null
        d.entryId?.let { return it }
        val id = session.save(null, d.kind, d.folderId, d.title, d.body)
        markSaved(d, id, meta = false)
        id
    }

    /** What goes into the container for one attachment. */
    private class Upload(
        val data: ByteArray,
        val mime: String,
        val thumbnail: ByteArray? = null,
        val durationMs: Long = 0,
        val width: Int = 0,
        val height: Int = 0,
        val name: String = "",
    )

    /**
     * For [forDraft] (default: the draft open now): a slow [prepare] does not move it onto an
     * entry opened meanwhile.
     */
    private fun attach(forDraft: DraftRef? = draft()?.let(::DraftRef), prepare: () -> Upload?) {
        val start = forDraft ?: return
        if (draft()?.token != start.token) return fail(R.string.attachment_failed)
        if (guarded()) return
        _ui.update { it.copy(attaching = true) }
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val session = repo.session.value ?: return@launch
                val u = prepare() ?: return@launch
                val id = start.entryId ?: ensureSaved(session, start.token)
                if (id == null) {
                    u.data.fill(0)
                    fail(R.string.attachment_failed)
                    return@launch
                }
                session.addAttachment(id, u.data, u.mime, u.thumbnail, u.durationMs, u.width, u.height, u.name)
                u.data.fill(0)
                val list = session.entry(id)?.attachments.orEmpty()
                editDraftOf(id) { it.copy(attachments = list) }
                refresh(session)
            } catch (e: FilePrep.TooLarge) {
                fail(R.string.file_too_large, FilePrep.MAX_MB.toString())
            } catch (e: Exception) {
                fail(R.string.attachment_failed)
            } finally {
                _ui.update { it.copy(attaching = false) }
            }
        }
    }

    /** A photo first goes to the crop screen ([UiState.cropping]), then [finishCrop] stores it. */
    fun attachPhoto(jpeg: ByteArray, rotation: Int) = toCrop {
        ImagePrep.load(jpeg, rotation).also { jpeg.fill(0) }
    }

    fun attachFromGallery(uri: Uri) = toCrop {
        val raw = ImagePrep.read(getApplication(), uri)
        ImagePrep.load(raw).also { raw.fill(0) }
    }

    /**
     * Which draft the photo being cropped is for: its token and entry id only, no text. Set when
     * it starts loading; cleared when the crop ends and at lock.
     */
    @Volatile
    private var cropFor: DraftRef? = null

    private fun toCrop(load: () -> Bitmap) {
        if (guarded()) return
        val start = draft()?.let(::DraftRef) ?: return
        cropFor = start
        _ui.update { it.copy(attaching = true) }
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val bitmap = load()
                // Another entry opened while it loaded: the photo is not offered there.
                if (draft()?.token != start.token) {
                    cropFor = null
                    bitmap.recycle()
                    fail(R.string.attachment_failed)
                    return@launch
                }
                _ui.update { it.copy(cropping = bitmap) }
            } catch (e: Exception) {
                fail(R.string.attachment_failed)
            } finally {
                _ui.update { it.copy(attaching = false) }
            }
        }
    }

    fun finishCrop(bitmap: Bitmap, crop: android.graphics.RectF) {
        _ui.update { it.copy(cropping = null) }
        val target = cropFor
        cropFor = null
        attach(target) {
            val p = ImagePrep.finish(bitmap, crop)
            Upload(p.jpeg, "image/jpeg", p.thumbnail, width = p.width, height = p.height)
        }
    }

    fun cancelCrop() {
        cropFor = null
        _ui.update { it.copy(cropping = null) }
    }

    fun attachVoice(audio: ByteArray, durationMs: Long) = attach {
        Upload(audio, "audio/aac", durationMs = durationMs)
    }

    /** A video as it is (up to [FilePrep.MAX_BYTES]), with its first frame as the thumbnail. */
    fun attachVideo(uri: Uri) = attach {
        val f = FilePrep.read(getApplication(), uri)
        val p = FilePrep.probe(f.bytes, video = true)
        val mime = if (f.mime.startsWith("video/")) f.mime else "video/mp4"
        Upload(f.bytes, mime, p?.thumbnail, p?.durationMs ?: 0, p?.width ?: 0, p?.height ?: 0, f.name)
    }

    /**
     * Any file. Pictures go the way of photos instead (re-encoded, so their EXIF and location
     * stay out), videos get a thumbnail, audio its length.
     */
    fun attachFile(uri: Uri) {
        val type = getApplication<Application>().contentResolver.getType(uri).orEmpty()
        when {
            type.startsWith("image/") && type != "image/gif" && type != "image/svg+xml" -> attachFromGallery(uri)
            type.startsWith("video/") -> attachVideo(uri)
            else -> attach {
                val f = FilePrep.read(getApplication(), uri)
                val audio = f.mime.startsWith("audio/")
                val duration = if (audio) FilePrep.probe(f.bytes, video = false)?.durationMs ?: 0 else 0
                Upload(f.bytes, f.mime, durationMs = duration, name = f.name)
            }
        }
    }

    /** The decrypted bytes of an attachment; the caller zeroes them when done. */
    suspend fun attachmentBytes(id: String): ByteArray? = withContext(Dispatchers.IO) {
        runCatching { repo.session.value?.attachmentData(id) }.getOrNull()
    }

    /** A one-off content URI for opening [a] in another app; served from memory until the vault locks. */
    suspend fun shareUri(a: AttachmentInfo): Uri? = withContext(Dispatchers.IO) {
        runCatching {
            val bytes = repo.session.value?.attachmentData(a.attachmentId) ?: return@runCatching null
            AttachmentProvider.share(getApplication(), bytes, a.mime, a.name.ifEmpty { "file" })
        }.getOrNull()
    }

    /** The attachment a place is being picked for; here, so that turning the phone keeps it. */
    @Volatile
    private var saving: AttachmentInfo? = null

    /** The picker for [a] is about to open: the file name to offer. It says nothing of the entry. */
    fun startSaving(a: AttachmentInfo): String {
        saving = a
        val type = when {
            a.isImage -> "image"
            a.mime.startsWith("video/") -> "video"
            else -> "file"
        }
        val ext = MimeTypeMap.getSingleton().getExtensionFromMimeType(a.mime)
        return a.name.ifEmpty { if (ext != null) "$type.$ext" else type }
    }

    /**
     * Writes a plain copy of the attachment where the user chose ([uri]; null: cancelled). It
     * leaves the vault unencrypted.
     */
    fun saveAttachment(uri: Uri?) {
        val a = saving
        saving = null
        if (uri != null) saveAttachment(a, uri)
    }

    private fun saveAttachment(a: AttachmentInfo?, uri: Uri) = work {
        val bytes = a?.let { repo.session.value?.attachmentData(it.attachmentId) }
        if (bytes == null) {
            // Locked while the picker was open. It has already made the file: take it away,
            // unless it holds something (an existing one was picked).
            val resolver = getApplication<Application>().contentResolver
            runCatching {
                val size = resolver.openFileDescriptor(uri, "r")?.use { it.statSize }
                if (size == 0L) DocumentsContract.deleteDocument(resolver, uri)
            }
            return@work fail(R.string.file_save_locked)
        }
        try {
            getApplication<Application>().contentResolver.openOutputStream(uri, "wt")?.use { it.write(bytes) } ?: error("no output")
        } finally {
            bytes.fill(0)
        }
        done(R.string.file_saved)
    }

    fun removeAttachment(a: AttachmentInfo) {
        if (guarded()) return
        val id = draft()?.entryId ?: return
        removeAttachment(id, a)
    }

    private fun removeAttachment(id: String, a: AttachmentInfo) = quiet {
        val session = repo.session.value ?: return@quiet
        if (player.playingId == a.attachmentId) stopVoice()
        session.removeAttachment(id, a.attachmentId)
        thumbs.remove(a.attachmentId)
        embeds.remove(a.attachmentId)
        val list = session.entry(id)?.attachments.orEmpty()
        editDraftOf(id) { d ->
            val body = d.body.split('\n').filterNot { Md.parseEmbed(it)?.id == a.attachmentId }.joinToString("\n")
            d.copy(attachments = list, body = body)
        }
        refresh(session)
    }

    fun toggleVoice(a: AttachmentInfo) {
        if (player.playingId == a.attachmentId) return stopVoice()
        quiet {
            val session = repo.session.value ?: return@quiet
            val audio = session.attachmentData(a.attachmentId)
            withMain { player.play(a.attachmentId, audio) { _ui.update { it.copy(playingId = null) } } }
            _ui.update { it.copy(playingId = a.attachmentId) }
        }
    }

    fun stopVoice() {
        player.stop()
        _ui.update { it.copy(playingId = null) }
    }

    private fun withMain(block: () -> Unit) {
        viewModelScope.launch(Dispatchers.Main) { block() }
    }

    override fun onCleared() {
        pendingExport?.let(repo::discard)
        player.stop()
        thumbs.evictAll()
        embeds.evictAll()
    }


    fun toggleDraftPinned() = editDraft { it.copy(pinned = !it.pinned) }

    fun setDraftDiaryDate(day: java.time.LocalDate) = if (guarded()) Unit else editDraft { it.copy(diaryDate = day.toEpochDay().toInt()) }

    fun setDiaryCalendar(on: Boolean) = updateAppSettings(_ui.value.appSettings.copy(diaryCalendar = on))

    fun setDraftColor(color: Int) = editDraft { it.copy(color = color) }

    fun setDraftFolder(folderId: String?) = editDraft { it.copy(folderId = folderId) }

    fun editTitle(title: String) {
        repo.touch()
        if (guarded()) return
        editDraft { it.copy(title = title) }
    }

    fun editBody(body: String) {
        repo.touch()
        if (guarded()) return
        editDraft { it.copy(body = body) }
    }

    /** Saved at once: the entry then holds both texts, whatever is edited next. */
    fun appendConflict() {
        if (guarded()) return
        editDraft { it.withConflict() }
        quiet { repo.session.value?.let(::saveDraft) }
    }

    /** Back to where the entry was opened from: the linking entry, the graph or the list. */
    fun closeEditor() = work {
        withMain { stopVoice() }
        val session = repo.session.value ?: return@work
        val back = (_ui.value.screen as? Screen.Editor)?.back
        burnOpen(session)
        saveDraft(session)
        when (back) {
            is Back.Entry -> {
                refresh(session)
                if (session.entry(back.id) != null) open(session, back.id, back.then) else showList(session)
            }
            is Back.Graph -> {
                refresh(session)
                _ui.update { it.copy(screen = Screen.Graph(back.focus, back.then), links = session.noteLinks()) }
            }
            null -> showList(session)
        }
    }

    /** The editor's delete moves the entry to the trash, with undo on the list. */
    fun deleteEntry() {
        val start = draft() ?: return
        deleteEntry(start.entryId)
    }

    private fun deleteEntry(id: String?) = work {
        val session = repo.session.value ?: return@work
        if (id != null) {
            session.trash(listOf(id))
            _ui.update { it.copy(justTrashed = listOf(id)) }
        }
        showList(session)
    }

    fun openSettings() = work {
        val session = repo.session.value ?: return@work
        _ui.update {
            it.copy(
                screen = Screen.Settings,
                wipeArmed = session.wipeArmed(),
                reclaimableBlocks = session.reclaimableBlocks().toInt(),
                purgeManual = session.purgeMode() == PurgeMode.MANUAL,
                pendingPurgeBlocks = session.pendingPurgeBlocks().toInt(),

                info = null,
            )
        }
    }

    /** A copy of this container from another phone or an older backup; see [VaultRepository.mergeFrom]. */
    fun merge(uri: Uri, limit: UInt = VaultRepository.MERGE_LIMIT) = work {
        val result = runCatching { resolver.openInputStream(uri)?.use { repo.mergeFrom(it, limit) } ?: error("no input") }
        val merged = result.getOrNull()
        when {
            result.isFailure -> fail(if (result.exceptionOrNull() is CoreException.Invalid) R.string.not_this_container else R.string.error_generic)
            merged is MergeResult.TooLarge -> _ui.update { it.copy(largeMerge = LargeMerge(uri, merged.blocks)) }
            merged is MergeResult.Merged && merged.blocks == 0u -> done(R.string.merge_nothing)
            else -> {
                repo.session.value?.let(::refresh)
                done(R.string.merge_done)
            }
        }
    }

    /** The user saw how much a copy would add and agreed ([LargeMerge.uri] null: the sync file). */
    fun confirmLargeMerge() {
        val large = _ui.value.largeMerge ?: return
        _ui.update { it.copy(largeMerge = null) }
        if (large.uri != null) merge(large.uri, UInt.MAX_VALUE) else work { syncNowWith(UInt.MAX_VALUE) }
    }

    fun dismissLargeMerge() = _ui.update { it.copy(largeMerge = null) }

    /**
     * This phone syncs with [uri] from now on. The app keeps its access to the document across
     * restarts; the choice is this phone's (another phone has its own link to the same file).
     */
    fun startSync(uri: Uri, fresh: Boolean) = work {
        val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        resolver.takePersistableUriPermission(uri, flags)
        val name = displayName(uri)
        updateAppSettings(settings.values.value.copy(syncUri = uri.toString(), syncName = name))
        _ui.update { it.copy(syncName = name) }
        syncNowWith(VaultRepository.MERGE_LIMIT, fresh)
    }

    fun stopSync() = work {
        settings.values.value.syncUri?.let { u ->
            val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            runCatching { resolver.releasePersistableUriPermission(Uri.parse(u), flags) }
        }
        updateAppSettings(settings.values.value.copy(syncUri = null, syncName = null))
        _ui.update { it.copy(syncName = null) }
        done(R.string.sync_stopped)
    }

    fun syncNow() = work { syncNowWith(VaultRepository.MERGE_LIMIT) }

    private fun syncNowWith(limit: UInt, fresh: Boolean = false) {
        val uri = settings.values.value.syncUri?.let(Uri::parse) ?: return
        val result = runCatching { sync(uri, limit, fresh) }
        val merged = result.getOrNull()
        val problem = result.exceptionOrNull() as? SyncFileProblem
        when {
            merged is MergeResult.TooLarge -> _ui.update { it.copy(largeMerge = LargeMerge(null, merged.blocks)) }
            result.isSuccess -> done(R.string.sync_done)
            problem?.otherContainer == true -> _ui.update { it.copy(joinSync = true) }
            problem != null -> fail(R.string.sync_not_container, problem.bytes.toString())
            else -> fail(R.string.sync_failed)
        }
    }

    /** elapsedRealtime of the last finished sync; see [autoSync]. */
    @Volatile
    private var lastSync = 0L

    /**
     * At start, on unlock, at lock and when the app goes to the background, with a vault open or
     * not. [throttled] (leaving the app) skips a sync within [SYNC_EVERY_MS] of the last one:
     * every upload is a new version for the provider (and one more copy, R13), and some drive
     * apps choke on a file rewritten over and over. Quiet: a failure, or a copy too large to
     * take in unasked, waits for "Sync now".
     */
    private fun autoSync(throttled: Boolean = false) {
        val uri = settings.values.value.syncUri?.let(Uri::parse) ?: return
        if (throttled && lastSync != 0L && SystemClock.elapsedRealtime() - lastSync < SYNC_EVERY_MS) return
        runCatching { sync(uri, VaultRepository.MERGE_LIMIT) }
    }

    private fun sync(uri: Uri, limit: UInt, fresh: Boolean = false): MergeResult {
        val result = repo.syncWith(
            { resolver.openInputStream(uri) }, { resolver.openOutputStream(uri, "wt") }, { resolver.openFileDescriptor(uri, "rw") }, limit, fresh,
        )
        lastSync = SystemClock.elapsedRealtime()
        if (result is MergeResult.Merged && result.blocks > 0u) repo.session.value?.let { s ->
            runCatching { refresh(s) }
            runCatching { rebaseDraft(s) }
        }
        return result
    }

    private fun syncName(): String? = settings.values.value.let { v -> v.syncUri?.let { v.syncName ?: displayName(Uri.parse(it)) } }

    /** The sync document holds another container: this phone can become a copy of it (a restore). */
    fun dismissJoinSync() = _ui.update { it.copy(joinSync = false) }
    private fun displayName(uri: Uri): String = runCatching {
        resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        }
    }.getOrNull() ?: getApplication<Application>().getString(R.string.sync_file_unnamed)

    /** This vault as Markdown files and attachments in a ZIP, unencrypted, straight into [uri]. */
    fun exportMarkdown(uri: Uri) = work {
        val session = repo.session.value ?: return@work
        resolver.openOutputStream(uri, "wt")?.use { MarkdownExport.write(session, it) } ?: error("no output")
        done(R.string.md_export_done)
    }

    fun setPurgeManual(manual: Boolean) = work {
        val session = repo.session.value ?: return@work
        session.setPurgeMode(if (manual) PurgeMode.MANUAL else PurgeMode.IMMEDIATE)
        _ui.update { it.copy(purgeManual = manual) }
    }

    fun purgeNow() = work {
        val session = repo.session.value ?: return@work
        session.purgeNow()
        _ui.update {
            it.copy(pendingPurgeBlocks = 0, reclaimableBlocks = session.reclaimableBlocks().toInt())
        }
        done(R.string.purge_done)
    }

    fun reclaimSpace() = work {
        repo.reclaimSpace()
        _ui.update { it.copy(reclaimableBlocks = 0) }
        done(R.string.reclaim_done)
    }

    fun closeSettings() = work {
        repo.session.value?.let(::showList)
    }

    /** Also adds, replaces or removes the key file: [oldKeyfile] opens the vault now, [newKeyfile] will. */
    fun changePassword(old: String, oldKeyfile: ByteArray?, new: String, repeat: String, newKeyfile: ByteArray?) {
        when {
            old.isEmpty() || new.isEmpty() -> fail(R.string.password_empty)
            new != repeat -> fail(R.string.passwords_differ)
            else -> work {
                val hadBiometrics = biometrics.on.value
                when (repo.changePassword(old, oldKeyfile, new, newKeyfile)) {
                    ChangePasswordResult.CHANGED -> done(if (hadBiometrics) R.string.password_changed_bio else R.string.password_changed)
                    ChangePasswordResult.WRONG_PASSWORD -> slowFail(R.string.wrong_password)
                    ChangePasswordResult.PASSWORD_TAKEN -> slowFail(R.string.password_taken)
                }
            }
        }
    }

    fun armWipe(targetPassword: String, keyfile: ByteArray?) {
        if (targetPassword.isEmpty()) return fail(R.string.password_empty)
        work {
            when (repo.armWipe(targetPassword, keyfile)) {
                ArmWipeResult.ARMED -> {
                    _ui.update { it.copy(wipeArmed = true) }
                    done(R.string.wipe_armed)
                }
                ArmWipeResult.NOT_FOUND -> slowFail(R.string.wipe_not_found)
                ArmWipeResult.SAME_VAULT -> slowFail(R.string.wipe_same_vault)
            }
        }
    }

    fun disarmWipe() = work {
        repo.disarmWipe()
        _ui.update { it.copy(wipeArmed = false) }
        done(R.string.wipe_disarmed)
    }

    fun deleteVault() = work { repo.deleteVault() }

    // ---- Backup and transfer ----------------------------------------------------------------

    private val resolver get() = getApplication<Application>().contentResolver

    /** Exported vault waiting for the save dialog. Ciphertext, under the export password. */
    @Volatile
    private var pendingExport: java.io.File? = null

    fun backup(uri: Uri) = work {
        resolver.openOutputStream(uri, "wt")?.use(repo::backupTo) ?: error("no output")
        done(R.string.backup_done)
    }

    fun restore(uri: Uri, password: String, keyfile: ByteArray?) {
        if (password.isEmpty()) return fail(R.string.password_empty)
        work {
            val ok = runCatching { resolver.openInputStream(uri)?.use { repo.restoreFrom(it, password, keyfile) } ?: error("no input") }
            when {
                ok.isFailure -> fail(if (ok.exceptionOrNull() is CoreException.Invalid) R.string.not_a_backup else R.string.error_generic)
                ok.getOrNull() == false -> slowFail(R.string.restore_not_found)
                else -> done(R.string.restore_done)
            }
        }
    }

    fun importVault(uri: Uri, password: String, keyfile: ByteArray?) {
        if (password.isEmpty()) return fail(R.string.password_empty)
        work {
            val result = resolver.openInputStream(uri)?.use { repo.importVault(it, password, keyfile) } ?: error("no input")
            when (result) {
                is ImportResult.NotFound -> slowFail(R.string.import_not_found)
                is ImportResult.Created -> done(R.string.import_created)
                is ImportResult.Merged -> done(if (result.entries == 0u) R.string.import_nothing else R.string.import_merged)
            }
            repo.session.value?.let(::refresh)
        }
    }

    /** First half of an export: encrypt into a temporary file, then ask where to save it. */
    fun prepareExport(password: String, repeat: String) {
        when {
            password.isEmpty() -> fail(R.string.password_empty)
            password != repeat -> fail(R.string.passwords_differ)
            else -> work {
                pendingExport?.let(repo::discard)
                pendingExport = repo.exportVault(password)
                _ui.update { it.copy(exportReady = true) }
            }
        }
    }

    /** Second half: [uri] is where the user chose to save it, or null if they cancelled. */
    fun finishExport(uri: Uri?) {
        _ui.update { it.copy(exportReady = false) }
        val file = pendingExport ?: return
        pendingExport = null
        work {
            try {
                if (uri != null) {
                    resolver.openOutputStream(uri, "wt")?.use { out -> file.inputStream().use { it.copyTo(out) } } ?: error("no output")
                    done(R.string.export_done)
                }
            } finally {
                repo.discard(file)
            }
        }
    }

    /** Saves of the open draft never overlap: two at once would make a new entry twice. */
    private val saveLock = Any()

    /**
     * The open draft: a text revision if the text changed, then each setting changed in the
     * editor since it was opened or last saved ([Draft.base]).
     */
    /** [only]: save the open draft only if it is still that one (see [Draft.token]). */
    private fun saveDraft(session: Session, only: Long? = null): Unit = synchronized(saveLock) {
        val first = draft()?.takeIf { only == null || it.token == only } ?: return
        if (first.burnt) return
        if (first.entryId == null && first.empty) return
        if (first.entryId != null && !first.dirty && !first.metaDirty) return
        repo.exclusive { saveDraftNow(session, first.token) }
    }

    /**
     * [saveDraft] with no merge coming in: an entry a sync changed since the draft last read
     * it is taken in first ([Draft.rebase]), so the save goes on top of that and not over it.
     */
    private fun saveDraftNow(session: Session, token: Long) {
        fun open() = draft()?.takeIf { it.token == token }
        open()?.entryId?.let { id ->
            val e = session.entry(id)
            val d = open() ?: return
            if (e != null && d.entryId == id && (e.title != d.savedTitle || e.body != d.savedBody || Meta.of(e) != d.base)) {
                editDraftOf(id) { it.rebase(e) }
            }
        }
        val ready = open() ?: return
        if (ready.burnt) return
        if (ready.entryId == null && ready.empty) return
        if (ready.entryId != null && !ready.dirty && !ready.metaDirty) return
        // A version offered for merging and not taken in yet: this save would replace it, so it
        // goes below the text instead of away (closing the editor would lose the offer).
        if (ready.conflictBody != null && ready.entryId != null) editDraftOf(ready.entryId) { it.withConflict() }
        val d = open() ?: return
        val id = if (d.dirty || d.entryId == null) {
            session.save(d.entryId, d.kind, d.folderId, d.title, d.body)
        } else {
            d.entryId
        }
        // A new entry keeps its id now: should a setting below fail, the next save goes to it
        // (the settings are then written again) instead of making a second entry.
        if (d.entryId == null) markSaved(d, id, meta = false)
        val ids = listOf(id)
        // Only what changed here: the rest may have changed on another phone since (sync).
        val b = d.base
        if (d.kind == EntryKind.TODO) {
            if (d.done != b.done) session.setDone(id, d.done)
            if (d.dueDate != b.dueDate) session.setDue(ids, d.dueDate)
            // A new date re-anchors the rule (the core keeps it anchored to its date).
            if (d.dueDate != null && (d.repeat != b.repeat || d.dueDate != b.dueDate)) session.setRepeat(id, d.repeat, today())
        }
        if (d.kind == EntryKind.DIARY && d.diaryDate != null && d.diaryDate != b.diaryDate) session.setDiaryDate(id, d.diaryDate)
        if (d.pinned != b.pinned) session.setPinned(ids, d.pinned)
        if (d.color != b.color) session.setColor(ids, d.color)
        if (d.folderId != b.folderId) session.moveToFolder(ids, d.folderId)
        if (d.tags != b.tags) session.setTags(id, d.tags)
        val stored = session.entry(id)
        if (stored == null) return markSaved(d, id, meta = true)
        editDraft { now -> if (now.token != d.token || (now.entryId != d.entryId && now.entryId != id)) now else now.afterSave(d, id, stored) }
    }

    /**
     * The open draft, text and settings, while the editor stays open: when the app goes to the
     * background (the system may kill it there) and every [AUTOSAVE_MS] while it has changes,
     * so a crash loses two minutes at most. Not more often: every save is a commit with its own
     * portion of chaff (docs/t5-simulation.md counts each such save as a write).
     */
    private fun autosave(session: Session) = saveDraft(session)

    /**
     * The saved text (and with [meta] the settings) are [d]'s; changes made meanwhile stay
     * unsaved. Another draft open by now is left alone.
     */
    private fun markSaved(d: Draft, id: String, meta: Boolean) = editDraft { now ->
        if (now.token != d.token || now.entryId != d.entryId) now
        else now.copy(entryId = id, savedTitle = d.title, savedBody = d.body, base = if (meta) d.meta else now.base)
    }

    /** The entry id of the draft [token], if that draft is still the one open (and saved). */
    private fun entryOf(token: Long): String? = draft()?.takeIf { it.token == token }?.entryId

    /** Changes the open draft only if it is still entry [id]. */
    private fun editDraftOf(id: String, change: (Draft) -> Draft) = editDraft { if (it.entryId == id) change(it) else it }

    /** The open draft takes in what a sync changed in its entry; see [Draft.rebase]. */
    private fun rebaseDraft(session: Session): Unit = synchronized(saveLock) {
        val id = draft()?.entryId ?: return
        val e = session.entry(id) ?: return
        editDraftOf(id) { it.rebase(e) }
    }


    private fun refresh(session: Session) {
        // Before the lists: the vault's first screen is already in its own colours.
        runCatching { themes.load(session) }
        readLists(session)
    }

    private fun readLists(session: Session) = _ui.update {
        val folders = session.folders()
        val all = session.entries()
        it.copy(
            entries = if (it.query.isBlank()) all else session.search(it.query),
            allEntries = all,
            folders = folders,
            tags = session.tags(),
            folderFilter = it.folderFilter?.takeIf { f -> folders.any { x -> x.folderId == f } },
            // The current folder is always in sight in the tree: just made, moved or linked to.
            openFolders = it.openFolders + folders.path(it.folderFilter).map { f -> f.folderId },
            searchFolder = it.searchFolder?.takeIf { f -> folders.any { x -> x.folderId == f } },
        )
    }

    private fun showList(session: Session) {
        burnDue(session)
        refresh(session)
        _ui.update { it.copy(screen = Screen.EntryList, error = null, info = null) }
    }

    /** Background work without the busy spinner, for instant list actions. */
    private fun quiet(block: () -> Unit) {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                block()
            } catch (e: CoreException.ReadOnly) {
                fail(R.string.entry_read_only)
            } catch (e: Exception) {
                fail(R.string.error_generic)
            }
        }
    }

    private fun draft(): Draft? = (_ui.value.screen as? Screen.Editor)?.draft

    private fun editDraft(change: (Draft) -> Draft) = _ui.update { state ->
        val screen = state.screen as? Screen.Editor ?: return@update state
        state.copy(screen = screen.copy(draft = change(screen.draft)))
    }

    /** An autosave that did not go through: said, so the text is not taken for saved. */
    private fun failSave(e: Exception) = fail(
        when (e) {
            is CoreException.TooLarge -> R.string.entry_too_large
            is CoreException.ReadOnly -> R.string.entry_read_only
            else -> R.string.save_failed
        },
    )

    /**
     * At a lock whose save failed: the open draft, sealed under this vault's key, waits in
     * memory ([VaultRepository.sealedDraft]) for the next unlock of the same vault.
     */
    private fun sealUnsaved(session: Session) {
        val d = draft() ?: return
        if (d.burnt || (!d.dirty && !d.metaDirty)) return
        val bytes = UnsavedDraft.encode(d)
        try {
            repo.keepSealed(session.sealDraft(bytes))
        } catch (_: Exception) {
        } finally {
            bytes.fill(0)
        }
    }

    /** After an unlock: a draft sealed at a lock by this vault opens again in the editor. */
    private fun restoreUnsaved(session: Session) {
        // Newest first. Another vault's cannot be opened here: they stay for their vault, and
        // nothing shows. Older ones of this vault wait for its next unlock.
        val (sealed, bytes) = repo.sealedDrafts().asReversed().firstNotNullOfOrNull { s ->
            runCatching { session.openDraft(s) }.getOrNull()?.let { s to it }
        } ?: return
        repo.dropSealed(sealed)
        try {
            val d = UnsavedDraft.decode(bytes) ?: return
            val stored = d.entryId?.let { runCatching { session.entry(it) }.getOrNull() }
            // It burnt meanwhile (its time came, or it was read): its text must not come back
            // as a new entry. Nor once its time has passed, whatever happened to the entry.
            val burning = d.burnOnRead || d.burnAtMs != null
            if (burning && (stored == null || d.burnAtMs?.let { it <= System.currentTimeMillis() } == true)) return
            val draft = if (stored != null) {
                d.copy(
                    savedTitle = stored.title, savedBody = stored.body, base = Meta.of(stored), attachments = stored.attachments, updatedMs = stored.updatedMs,
                    readOnly = stored.readOnly, burnAtMs = stored.burnAtMs, burnOnRead = stored.burnOnRead,
                )
            } else {
                d.copy(entryId = null, savedTitle = "", savedBody = "", base = Meta())
            }
            _ui.update { it.copy(screen = Screen.Editor(draft), info = R.string.unsaved_restored) }
        } finally {
            bytes.fill(0)
        }
    }

    private fun fail(@StringRes message: Int, arg: String? = null) = _ui.update { it.copy(error = message, info = null, messageArg = arg) }

    /**
     * For every answer that tells whether a password opens a vault (wrong, taken, not found):
     * a fixed pause on top of Argon2id keeps in-app guessing slow even on fast phones.
     * Call from background work only.
     */
    private fun slowFail(@StringRes message: Int) {
        Thread.sleep(WRONG_PASSWORD_DELAY_MS)
        fail(message)
    }

    private fun done(@StringRes message: Int) = _ui.update { it.copy(info = message, error = null) }

    private companion object {
        const val WRONG_PASSWORD_DELAY_MS = 1_000L
        /** As many as the core keeps in one vault. */
        private const val MAX_FONTS = 16
        private const val EMBED_SIDE = 1440
        const val SYNC_EVERY_MS = 15 * 60_000L
        const val AUTOSAVE_MS = 120_000L
        const val BURN_CHECK_MS = 20_000L
    }

    private fun work(block: () -> Unit) {
        _ui.update { it.copy(busy = true, error = null, info = null) }
        viewModelScope.launch(Dispatchers.IO) {
            try {
                block()
            } catch (e: CoreException.TooLarge) {
                fail(R.string.entry_too_large)
            } catch (e: CoreException.ReadOnly) {
                fail(R.string.entry_read_only)
            } catch (e: Exception) {
                fail(R.string.error_generic)
            } finally {
                _ui.update { it.copy(busy = false) }
            }
        }
    }
}

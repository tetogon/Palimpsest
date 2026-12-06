package app.palimpsest

import android.os.ParcelFileDescriptor
import android.os.SystemClock
import app.palimpsest.ffi.ArmWipeResult
import app.palimpsest.ffi.ChangePasswordResult
import app.palimpsest.ffi.Container
import app.palimpsest.ffi.ImportResult
import app.palimpsest.ffi.Session
import app.palimpsest.ffi.CoreException
import app.palimpsest.ffi.MergeResult
import app.palimpsest.ffi.backupOpens
import app.palimpsest.ffi.restoreContainer
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream

/**
 * Process-wide owner of the container (Rust core) and of the single open session.
 * [transfers] holds files on their way in or out; they are ciphertext only.
 */
/** The sync document is a copy of another container, or not a container at all ([bytes] long). */
class SyncFileProblem(val otherContainer: Boolean, val bytes: Long) : Exception()

class VaultRepository(private val file: File, private val transfers: File) {
    companion object {
        /** Blocks a merge or a sync takes in without asking: 50 MiB. */
        val MERGE_LIMIT = 12_800u
        private const val BLOCK_SIZE = 4096L
    }

    @Volatile
    private var opened: Container? = null

    /** Opened (and on first launch created) off the main thread by the first caller. */
    val container: Container
        get() = opened ?: synchronized(this) {
            opened ?: Container.openOrCreate(file.absolutePath).also { opened = it }
        }

    init {
        transfers.deleteRecursively() // left over from an interrupted transfer
    }

    private val _session = MutableStateFlow<Session?>(null)
    val session: StateFlow<Session?> = _session

    /** Called right before locking so unsaved editor text is committed, not lost. */
    @Volatile
    var beforeLock: ((Session) -> Unit)? = null

    /** Called when the app goes to the background, to save the editor's text (see [flush]). */
    @Volatile
    var onBackground: ((Session?) -> Unit)? = null

    /**
     * The app left the foreground, where the system may kill it: save what is unsaved and
     * sync, with a vault open or not.
     */
    fun flush() {
        runCatching { onBackground?.invoke(_session.value) }
    }

    /** Called after the vault is locked, to sync the blocks the session wrote last. */
    @Volatile
    var afterLock: (() -> Unit)? = null

    /** Called after the vault is locked or deleted (clears our clipboard content). */
    @Volatile
    var onLocked: (() -> Unit)? = null

    /** elapsedRealtime of the last touch or keystroke, for the idle lock. */
    @Volatile
    var lastActivity = SystemClock.elapsedRealtime()
        private set

    fun touch() {
        lastActivity = SystemClock.elapsedRealtime()
    }

    /** [keyfile]: the digest of a key file ([app.palimpsest.ui.Keyfiles]), if one is used. */
    fun unlock(password: String, keyfile: ByteArray?): Boolean {
        val s = container.unlock(password, keyfile) ?: return false
        touch()
        _session.value = s
        return true
    }

    /** Returns false if the password already belongs to a vault. */
    fun createVault(password: String, keyfile: ByteArray?): Boolean {
        val s = container.createVault(password, keyfile) ?: return false
        touch()
        _session.value = s
        return true
    }

    fun changePassword(old: String, oldKeyfile: ByteArray?, new: String, newKeyfile: ByteArray?): ChangePasswordResult =
        container.changePassword(requireSession(), old, oldKeyfile, new, newKeyfile)

    fun armWipe(targetPassword: String, keyfile: ByteArray?): ArmWipeResult = container.armWipe(requireSession(), targetPassword, keyfile)

    fun disarmWipe() = container.disarmWipe(requireSession())

    /** Own PAD blocks freed; the file shrinks by that many 4 KiB blocks. */
    fun reclaimSpace(): Int = container.reclaimSpace(requireSession()).toInt()

    fun deleteVault() {
        val s = requireSession()
        container.deleteVault(s)
        AttachmentProvider.clear()
        _session.value = null
        s.close()
        onLocked?.invoke()
    }

    fun lock() {
        val s = _session.value ?: return
        runCatching { beforeLock?.invoke(s) }
        s.lock()
        AttachmentProvider.clear()
        _session.value = null
        s.close() // frees the native object; keys were already wiped by lock()
        onLocked?.invoke()
        afterLock?.invoke()
    }

    // ---- Backup and transfer (spec §11.7) --------------------------------------------------

    /** A fresh directory for one transfer: the core writes side files next to its files. */
    private fun scratch(): File = File(transfers, System.nanoTime().toString()).apply { mkdirs() }

    /** The whole container file, every vault and the chaff, as it is. */
    fun backupTo(out: OutputStream) {
        val dir = scratch()
        try {
            val copy = File(dir, "backup.bin")
            container.backupTo(copy.absolutePath)
            copy.inputStream().use { it.copyTo(out) }
        } finally {
            dir.deleteRecursively()
        }
    }

    /**
     * Replaces the container with a backup, if [password] opens a vault in it; false, with
     * nothing locked or replaced, otherwise. The open vault is locked first. Throws
     * [app.palimpsest.ffi.CoreException.Invalid] if the file cannot be a container.
     */
    fun restoreFrom(input: InputStream, password: String, keyfile: ByteArray?): Boolean {
        val dir = scratch()
        try {
            val copy = File(dir, "restore.bin")
            copy.outputStream().use { input.copyTo(it) }
            if (!backupOpens(copy.absolutePath, password, keyfile)) return false
            // No sync may touch the file while it is being replaced.
            synchronized(syncLock) {
                lock()
                synchronized(this) {
                    opened?.close()
                    opened = null
                    return restoreContainer(file.absolutePath, copy.absolutePath, password, keyfile)
                }
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    /**
     * Merges a copy of this container (another phone's, an older backup) into it: the blocks it
     * has and this file lacks are added, for every vault at once, without a password (spec
     * §7.3). The open vault re-reads itself. Nothing is added past [limit] blocks (see the core).
     * Throws [app.palimpsest.ffi.CoreException.Invalid] for a file of another container.
     */
    fun mergeFrom(input: InputStream, limit: UInt = MERGE_LIMIT): MergeResult {
        val dir = scratch()
        try {
            val copy = File(dir, "merge.bin")
            copy.outputStream().use { input.copyTo(it) }
            return mergeFile(copy, limit)
        } finally {
            dir.deleteRecursively()
        }
    }

    private fun mergeFile(copy: File, limit: UInt): MergeResult {
        val result = container.mergeFrom(copy.absolutePath, limit)
        if (result is MergeResult.Merged && result.blocks > 0u) {
            // Attachments erased here but referred to again come in with a second pass.
            val healed = runCatching { _session.value?.reload() }.getOrNull() ?: 0u
            if (healed > 0u) {
                container.mergeFrom(copy.absolutePath, UInt.MAX_VALUE)
                runCatching { _session.value?.reload() }
            }
        }
        return result
    }

    private val syncLock = Any()

    /**
     * Two-way sync with a document in a cloud drive (or a Syncthing folder), reached through the
     * system file picker: its blocks are merged in, then what it lacks is written into it in
     * place through [openRw] (blocks erased here since, new blocks at its end: see the core's
     * syncPatch). A provider that gives no seekable file, a torn document, or one that changed
     * meanwhile gets the whole container through [write] instead. An empty document just
     * receives the container. Nothing is written when the document already holds the same
     * blocks: every upload is one more copy for the provider.
     * Needs no open vault. Past [limit] blocks nothing is merged or written.
     */
    fun syncWith(
        open: () -> InputStream?,
        write: () -> OutputStream?,
        openRw: () -> ParcelFileDescriptor?,
        limit: UInt = MERGE_LIMIT,
        fresh: Boolean = false,
    ): MergeResult = synchronized(syncLock) {
        val dir = scratch()
        try {
            val remote = File(dir, "remote.bin")
            // A document just created through the picker is empty by definition: not read at all.
            if (!fresh) (open() ?: error("cannot read the sync file")).use { input -> remote.outputStream().use { input.copyTo(it) } }
            val remoteLen = remote.length()
            val result = if (remote.length() > 0) {
                try {
                    mergeFile(remote, limit)
                } catch (e: CoreException.Invalid) {
                    throw SyncFileProblem(otherContainer = e.message.orEmpty().contains("not a copy"), bytes = remote.length())
                }
            } else {
                MergeResult.Merged(0u)
            }
            if (result is MergeResult.TooLarge) return result
            // Measured before the merge, which drops a torn tail from the downloaded copy only.
            val whole = remoteLen > 0 && remoteLen % BLOCK_SIZE == 0L
            val patchFile = File(dir, "patch.bin")
            val patch = if (whole) runCatching { container.syncPatch(remote.absolutePath, patchFile.absolutePath) }.getOrNull() else null
            val done = when {
                patch == null -> false
                patch.overwrites == 0u && patch.appends == 0u -> true
                else -> applyPatch(openRw, patchFile, remoteLen)
            }
            if (!done) {
                val local = File(dir, "local.bin")
                container.backupTo(local.absolutePath)
                if (!sameContent(local, remote)) {
                    (write() ?: error("cannot write the sync file")).use { out -> local.inputStream().use { it.copyTo(out) } }
                }
            }
            result
        } finally {
            dir.deleteRecursively()
        }
    }

    /**
     * Writes the records of [patch] (a u64 little-endian offset, then a 4096-byte block) into
     * the document at their offsets. False, to write the whole container instead, when the
     * provider gives no seekable file or the document is no longer [expectedLen] bytes long.
     * Overwrites come before appends: cut short, the document holds old blocks or a torn tail,
     * both of which the next sync handles.
     */
    private fun applyPatch(openRw: () -> ParcelFileDescriptor?, patch: File, expectedLen: Long): Boolean = try {
        val pfd = openRw()
        pfd?.use { fd ->
            // Not closed on its own: the descriptor belongs to `fd`.
            val channel = FileOutputStream(fd.fileDescriptor).channel
            if (channel.size() != expectedLen) return@use false
            val record = ByteArray(8 + BLOCK_SIZE.toInt())
            check(patch.length() % record.size == 0L) { "torn patch" }
            java.io.DataInputStream(patch.inputStream().buffered(1 shl 16)).use { input ->
                repeat((patch.length() / record.size).toInt()) {
                    input.readFully(record)
                    val buf = java.nio.ByteBuffer.wrap(record)
                    val at = buf.order(java.nio.ByteOrder.LITTLE_ENDIAN).getLong(0)
                    buf.position(8)
                    var pos = at
                    while (buf.hasRemaining()) pos += channel.write(buf, pos)
                }
            }
            runCatching { fd.fileDescriptor.sync() }
            true
        } ?: false
    } catch (e: Exception) {
        false
    }

    private fun sameContent(a: File, b: File): Boolean {
        if (a.length() != b.length()) return false
        a.inputStream().buffered().use { x ->
            b.inputStream().buffered().use { y ->
                while (true) {
                    val c = x.read()
                    if (c != y.read()) return false
                    if (c < 0) return true
                }
            }
        }
    }

    /**
     * Writes this vault, under [password], into a new container file and returns it; the
     * caller copies it out and calls [discard].
     */
    fun exportVault(password: String): File {
        val copy = File(scratch(), "export.bin")
        container.exportVault(requireSession(), copy.absolutePath, password)
        return copy
    }

    fun discard(export: File) {
        export.parentFile?.deleteRecursively()
    }

    /** Copies the vault [password] opens in [input] into this container (see the core). */
    fun importVault(input: InputStream, password: String, keyfile: ByteArray?): ImportResult {
        val dir = scratch()
        try {
            val copy = File(dir, "import.bin")
            copy.outputStream().use { input.copyTo(it) }
            return container.importVault(copy.absolutePath, password, keyfile, _session.value)
        } finally {
            dir.deleteRecursively()
        }
    }

    private fun requireSession() = checkNotNull(_session.value) { "vault is locked" }
}

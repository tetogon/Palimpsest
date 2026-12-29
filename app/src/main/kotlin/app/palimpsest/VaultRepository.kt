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

/** The sync document kept changing under every attempt: another phone is writing it. */
class SyncFileChanging : Exception()

class VaultRepository(private val file: File, private val transfers: File) {
    companion object {
        /** Blocks a merge or a sync takes in without asking: 50 MiB. */
        val MERGE_LIMIT = 12_800u
        private const val BLOCK_SIZE = 4096L
        private const val SYNC_ATTEMPTS = 3
        /** Sealed drafts kept at most; see [keepSealed]. */
        private const val MAX_SEALED = 8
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

    /**
     * Forgets the key a fingerprint opens a vault with ([Biometrics.forget]). Nobody knows
     * which vault it is for, so it goes whenever that may be one that is gone or has a new
     * password; it can always be turned on again.
     */
    @Volatile
    var forgetBiometrics: () -> Unit = {}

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
        // The vault destroyed just now may be the one the fingerprint opened: with an earlier
        // copy of the file, its key would still read it.
        if (s.ruleFired()) forgetBiometrics()
        touch()
        _session.value = s
        return true
    }

    /**
     * Opens the vault [quickKey] was made for; false if it no longer opens one. A wipe rule
     * fires here as well; the key is this vault's then, not the destroyed one's, and stays.
     */
    fun unlockWith(quickKey: ByteArray): Boolean {
        val s = container.unlockWith(quickKey) ?: return false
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
        container.changePassword(requireSession(), old, oldKeyfile, new, newKeyfile).also {
            if (it == ChangePasswordResult.CHANGED) forgetBiometrics()
        }

    fun armWipe(targetPassword: String, keyfile: ByteArray?): ArmWipeResult = container.armWipe(requireSession(), targetPassword, keyfile)

    fun disarmWipe() = container.disarmWipe(requireSession())

    /** Own PAD blocks freed; the file shrinks by that many 4 KiB blocks. */
    fun reclaimSpace(): Int = container.reclaimSpace(requireSession()).toInt()

    fun deleteVault() {
        val s = requireSession()
        container.deleteVault(s)
        forgetBiometrics()
        AttachmentProvider.clear()
        _session.value = null
        s.close()
        onLocked?.invoke()
    }

    /**
     * Drafts that could not be saved when their vault locked, each sealed under its own vault's
     * key (Session.sealDraft), oldest first: only in memory (a file would tell that a vault
     * exists), so they last until the process ends. Read back at the next unlock of the vault
     * that sealed them; one vault cannot tell another's apart from noise.
     */
    private val sealed = ArrayList<ByteArray>()

    fun keepSealed(draft: ByteArray) = synchronized(sealed) {
        sealed.add(draft)
        while (sealed.size > MAX_SEALED) sealed.removeAt(0)
    }

    fun sealedDrafts(): List<ByteArray> = synchronized(sealed) { sealed.toList() }

    fun dropSealed(draft: ByteArray) = synchronized(sealed) { sealed.removeAll { it === draft } }

    /**
     * Locks whatever happens: a lock is a promise (timer, screen off). A save that fails in
     * [beforeLock] does not keep the vault open ([beforeLock] seals what it could not save), and
     * an end-of-session write that fails (a full disk) does not stop the rest: the core has
     * wiped the keys by then either way, and the app forgets the session and its files.
     */
    fun lock() {
        val s = _session.value ?: return
        runCatching { beforeLock?.invoke(s) }
        try {
            s.lock()
        } catch (_: Exception) {
        } finally {
            runCatching { AttachmentProvider.clear() }
            _session.value = null
            runCatching { s.close() } // frees the native object; keys were already wiped by lock()
            runCatching { onLocked?.invoke() }
            runCatching { afterLock?.invoke() }
        }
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
                    return restoreContainer(file.absolutePath, copy.absolutePath, password, keyfile).also { if (it) forgetBiometrics() }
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

    /** Held while blocks from another copy come in; see [exclusive]. */
    private val mergeLock = Any()

    /**
     * Runs [block] with no merge coming in meanwhile: an editor checks that its entry is as it
     * left it, then saves on top of that, with nothing in between.
     */
    fun <T> exclusive(block: () -> T): T = synchronized(mergeLock, block)

    private fun mergeFile(copy: File, limit: UInt): MergeResult = synchronized(mergeLock) {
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
     * syncPatch). A provider that gives no seekable file, or a torn document, gets the whole
     * container through [write] instead. A document another phone wrote meanwhile is read and
     * merged again, never overwritten unread. An empty document just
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
        // Another phone writing the document between our read and our write: read it again.
        var blocks = 0u
        repeat(SYNC_ATTEMPTS) { attempt ->
            val (result, finished) = syncOnce(open, write, openRw, limit, fresh && attempt == 0)
            if (result !is MergeResult.Merged) return result
            blocks += result.blocks
            if (finished) return MergeResult.Merged(blocks)
        }
        throw SyncFileChanging()
    }

    /**
     * One pass of [syncWith]: what was merged in, and false when the document changed meanwhile
     * and nothing was written to it.
     */
    private fun syncOnce(
        open: () -> InputStream?,
        write: () -> OutputStream?,
        openRw: () -> ParcelFileDescriptor?,
        limit: UInt,
        fresh: Boolean,
    ): Pair<MergeResult, Boolean> {
        val dir = scratch()
        try {
            val remote = File(dir, "remote.bin")
            // A document just created through the picker is empty by definition: not read at all.
            val seen = if (fresh) null else (open() ?: error("cannot read the sync file")).use { input ->
                remote.outputStream().use { digestOf(input, it) }
            }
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
            if (result is MergeResult.TooLarge) return result to true
            // Measured before the merge, which drops a torn tail from the downloaded copy only.
            val whole = remoteLen > 0 && remoteLen % BLOCK_SIZE == 0L
            val patchFile = File(dir, "patch.bin")
            val patch = if (whole) runCatching { container.syncPatch(remote.absolutePath, patchFile.absolutePath) }.getOrNull() else null
            val done = when {
                patch == null -> Patched.NO
                patch.overwrites == 0u && patch.appends == 0u -> Patched.YES
                else -> applyPatch(openRw, patchFile, remoteLen, seen)
            }
            if (done == Patched.CHANGED) return result to false
            if (done == Patched.NO) {
                val local = File(dir, "local.bin")
                container.backupTo(local.absolutePath)
                if (!sameContent(local, remote)) {
                    // Whole-file write: only if the document is still what was merged in, so a
                    // copy another phone wrote meanwhile is not replaced unread.
                    if (seen != null && !seen.contentEquals(open()?.use { digestOf(it, null) })) return result to false
                    (write() ?: error("cannot write the sync file")).use { out -> local.inputStream().use { it.copyTo(out) } }
                }
            }
            return result to true
        } finally {
            dir.deleteRecursively()
        }
    }

    private enum class Patched { YES, NO, CHANGED }

    /** SHA-256 of the whole of [channel], read at positions (its own position stays). */
    private fun digestAt(channel: java.nio.channels.FileChannel): ByteArray {
        val md = java.security.MessageDigest.getInstance("SHA-256")
        val buf = java.nio.ByteBuffer.allocate(1 shl 16)
        var pos = 0L
        while (true) {
            buf.clear()
            val n = channel.read(buf, pos)
            if (n < 0) break
            buf.flip()
            md.update(buf)
            pos += n
        }
        return md.digest()
    }

    /**
     * SHA-256 of all of [input], copied on into [copy] if given: tells whether the document is
     * still the one read before (the merge may cut a torn tail off the downloaded copy itself).
     */
    private fun digestOf(input: InputStream, copy: OutputStream?): ByteArray {
        val md = java.security.MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(1 shl 16)
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            md.update(buf, 0, n)
            copy?.write(buf, 0, n)
        }
        return md.digest()
    }

    /**
     * Writes the records of [patch] (a u64 little-endian offset, then a 4096-byte block) into
     * the document at their offsets. [Patched.NO], to write the whole container instead, when
     * the provider gives no seekable file; [Patched.CHANGED], to start over, when the document
     * is no longer [expectedLen] bytes long or no longer hashes to [seen] (another phone wrote
     * it meanwhile, maybe a whole other copy of the same length). Checked through the same
     * descriptor the records then go through. Overwrites come
     * before appends: cut short, the document holds old blocks or a torn tail, both of which the
     * next sync handles.
     */
    private fun applyPatch(openRw: () -> ParcelFileDescriptor?, patch: File, expectedLen: Long, seen: ByteArray?): Patched = try {
        val pfd = openRw()
        pfd?.use { fd ->
            // Not closed on their own: the descriptor belongs to `fd`.
            val channel = FileOutputStream(fd.fileDescriptor).channel
            if (channel.size() != expectedLen) return@use Patched.CHANGED
            if (seen != null && !seen.contentEquals(digestAt(java.io.FileInputStream(fd.fileDescriptor).channel))) return@use Patched.CHANGED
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
            Patched.YES
        } ?: Patched.NO
    } catch (e: Exception) {
        Patched.NO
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

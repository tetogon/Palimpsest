package app.palimpsest

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.MatrixCursor
import android.media.MediaDataSource
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.ParcelFileDescriptor
import android.os.ProxyFileDescriptorCallback
import android.os.storage.StorageManager
import android.provider.OpenableColumns
import android.system.ErrnoException
import android.system.OsConstants
import java.io.ByteArrayOutputStream
import java.io.FileNotFoundException
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import kotlin.concurrent.thread

/**
 * Attached files and videos, in memory like everything else.
 *
 * The cap is [MAX_BYTES], 8 MiB: the largest burst of chaff the container adds by itself
 * (2048 blocks, spec §9). An attachment up to that size in a hidden vault makes the file grow
 * by no more than chaff alone sometimes does; a larger one is growth that only writes to the
 * decoy can explain (threat model R3).
 */
object FilePrep {
    const val MAX_BYTES = 8 * 1024 * 1024
    const val MAX_MB = MAX_BYTES / (1024 * 1024)

    class TooLarge : Exception()

    class Picked(val bytes: ByteArray, val mime: String, val name: String)

    /** Reads the picked document, or throws [TooLarge] past [MAX_BYTES] without reading it all. */
    fun read(context: Context, uri: Uri): Picked {
        val r = context.contentResolver
        var name = ""
        var size = -1L
        runCatching {
            r.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    name = c.getString(0).orEmpty()
                    if (!c.isNull(1)) size = c.getLong(1)
                }
            }
        }
        if (size > MAX_BYTES) throw TooLarge()
        val out = ByteArrayOutputStream()
        (r.openInputStream(uri) ?: error("cannot open")).use { input ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                out.write(buf, 0, n)
                if (out.size() > MAX_BYTES) throw TooLarge()
            }
            buf.fill(0)
        }
        val mime = r.getType(uri)?.takeIf { it.contains('/') } ?: "application/octet-stream"
        return Picked(out.toByteArray(), mime, name.ifEmpty { uri.lastPathSegment.orEmpty() })
    }

    class Probe(val durationMs: Long, val width: Int, val height: Int, val thumbnail: ByteArray?)

    /** Length, size and a first frame of a video (or the length of audio), read from memory. */
    fun probe(bytes: ByteArray, video: Boolean): Probe? = runCatching {
        val r = MediaMetadataRetriever()
        try {
            r.setDataSource(MemorySource(bytes))
            val duration = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
            if (!video) return@runCatching Probe(duration, 0, 0, null)
            var w = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
            var h = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
            val rotation = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
            if (rotation == 90 || rotation == 270) w = h.also { h = w }
            val frame = r.getFrameAtTime(0, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
            val thumb = frame?.let { f -> ImagePrep.thumbnail(f).also { f.recycle() } }
            Probe(duration, w, h, thumb)
        } finally {
            r.release()
        }
    }.getOrNull()
}

/** A byte array as a media source, for players and the metadata reader. */
class MemorySource(private val data: ByteArray) : MediaDataSource() {
    override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
        if (position >= data.size) return -1
        val n = minOf(size.toLong(), data.size - position).toInt()
        System.arraycopy(data, position.toInt(), buffer, offset, n)
        return n
    }

    override fun getSize() = data.size.toLong()
    override fun close() = Unit
}

/**
 * Serves attached files to the app the user picks to open them, straight from memory: on
 * Android 8+ through a seekable proxy descriptor (PDF readers need to seek), on 7 through a
 * pipe. Files are forgotten, and their bytes zeroed, when the vault locks.
 */
class AttachmentProvider : ContentProvider() {
    private class Shared(val bytes: ByteArray, val mime: String, val name: String)

    companion object {
        private val shared = ConcurrentHashMap<String, Shared>()
        private val random = SecureRandom()
        private val handler by lazy { Handler(HandlerThread("attachment-proxy").apply { start() }.looper) }

        /** A content URI for [bytes]; the provider keeps them until [clear]. */
        fun share(context: Context, bytes: ByteArray, mime: String, name: String): Uri {
            val token = ByteArray(16).also(random::nextBytes).joinToString("") { "%02x".format(it) }
            shared[token] = Shared(bytes, mime, name)
            val last = name.replace(Regex("""[/\\\s]+"""), "_").ifEmpty { "file" }
            return Uri.Builder().scheme("content").authority(context.packageName + ".files").appendPath(token).appendPath(last).build()
        }

        fun clear() {
            shared.values.forEach { it.bytes.fill(0) }
            shared.clear()
        }
    }

    private fun of(uri: Uri) = uri.pathSegments.firstOrNull()?.let(shared::get)

    override fun onCreate() = true

    override fun getType(uri: Uri): String? = of(uri)?.mime

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, args: Array<out String>?, sort: String?): Cursor? {
        val s = of(uri) ?: return null
        val columns = projection?.filter { it == OpenableColumns.DISPLAY_NAME || it == OpenableColumns.SIZE }?.toTypedArray()
            ?: arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
        return MatrixCursor(columns, 1).apply {
            addRow(columns.map { if (it == OpenableColumns.SIZE) s.bytes.size.toLong() else s.name })
        }
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        if (mode != "r") throw SecurityException("read only")
        val s = of(uri) ?: throw FileNotFoundException()
        val data = s.bytes
        if (Build.VERSION.SDK_INT >= 26) {
            val storage = context!!.getSystemService(StorageManager::class.java)
            return storage.openProxyFileDescriptor(ParcelFileDescriptor.MODE_READ_ONLY, object : ProxyFileDescriptorCallback() {
                override fun onGetSize() = data.size.toLong()

                override fun onRead(offset: Long, size: Int, out: ByteArray): Int {
                    if (offset < 0) throw ErrnoException("read", OsConstants.EINVAL)
                    if (offset >= data.size) return 0
                    val n = minOf(size.toLong(), data.size - offset).toInt()
                    System.arraycopy(data, offset.toInt(), out, 0, n)
                    return n
                }

                override fun onRelease() = Unit
            }, handler)
        }
        val (read, write) = ParcelFileDescriptor.createPipe()
        thread(name = "attachment-pipe") {
            runCatching { ParcelFileDescriptor.AutoCloseOutputStream(write).use { it.write(data) } }
        }
        return read
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, args: Array<out String>?) = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<out String>?) = 0
}

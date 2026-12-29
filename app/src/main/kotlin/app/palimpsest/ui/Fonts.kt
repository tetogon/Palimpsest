package app.palimpsest.ui

import android.content.Context
import android.graphics.Typeface
import android.os.Build
import androidx.annotation.RequiresApi
import androidx.compose.ui.text.font.AndroidFont
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontLoadingStrategy
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontVariation
import androidx.compose.ui.text.font.FontWeight
import java.io.File
import java.nio.ByteBuffer

/** A font from the user's own file, ready to draw with. [id]: its attachment in the open vault, null for the whole app's. */
class LoadedFont(override val cssName: String, val id: String?, val face: Typeface) : ThemeCss.Font {
    val composed = FontFamily(FileFont(face))
}

/** Goes through Compose as a font and not as a ready typeface, so that bold and italic are made from it. */
private class FileFont(val typeface: Typeface) : AndroidFont(FontLoadingStrategy.Blocking, Loader, FontVariation.Settings()) {
    override val weight = FontWeight.Normal
    override val style = FontStyle.Normal

    private object Loader : TypefaceLoader {
        override fun loadBlocking(context: Context, font: AndroidFont) = (font as FileFont).typeface
        override suspend fun awaitLoad(context: Context, font: AndroidFont) = (font as FileFont).typeface
    }
}

object Fonts {
    /** Before Android 10 a font can only be read from a file, and a vault's must not be in one. */
    val fromMemory = Build.VERSION.SDK_INT >= 29

    /** Straight from memory: a vault's font never touches the disk unencrypted. Null if it is no font. */
    fun of(bytes: ByteArray): Typeface? {
        if (Build.VERSION.SDK_INT < 29 || !isFont(bytes)) return null
        return runCatching {
            val buffer = ByteBuffer.allocateDirect(bytes.size)
            buffer.put(bytes)
            buffer.rewind()
            typeface(android.graphics.fonts.Font.Builder(buffer).build())
        }.getOrNull()
    }

    fun of(file: File): Typeface? = runCatching {
        if (!isFont(file.inputStream().use { input -> ByteArray(4).also { input.read(it) } })) return null
        if (Build.VERSION.SDK_INT >= 29) typeface(android.graphics.fonts.Font.Builder(file).build()) else Typeface.createFromFile(file)
    }.getOrNull()

    /** With the phone's fonts behind it, for the letters it lacks. */
    @RequiresApi(29)
    private fun typeface(font: android.graphics.fonts.Font): Typeface =
        Typeface.CustomFallbackBuilder(android.graphics.fonts.FontFamily.Builder(font).build()).setSystemFallback("sans-serif").build()

    /** TrueType, OpenType or a collection, by its first bytes. */
    fun isFont(head: ByteArray): Boolean {
        if (head.size < 4) return false
        val tag = String(head, 0, 4, Charsets.ISO_8859_1)
        return tag == "\u0000\u0001\u0000\u0000" || tag == "OTTO" || tag == "true" || tag == "ttcf"
    }

    /**
     * What the theme calls a font: its file's name without the technical tail. Nothing that means
     * something in CSS or in a path, not a word for a font every phone has, and none of [taken].
     */
    fun nameFor(file: String, taken: Collection<String>): String {
        val base = file.substringAfterLast('/').replace(Regex("\\.(ttf|otf|ttc)$", RegexOption.IGNORE_CASE), "")
            .replace(Regex("[-_ ]*(VariableFont.*|Regular)$", RegexOption.IGNORE_CASE), "")
            .map { if (it.isLetterOrDigit()) it else ' ' }.joinToString("").replace(Regex(" +"), " ").trim().take(40).trim().ifEmpty { "Font" }
        fun free(name: String) = ThemeCss.Stock.of(name) == null && taken.none { it.equals(name, ignoreCase = true) }
        return if (free(base)) base else generateSequence(2) { it + 1 }.map { "$base $it" }.first(::free)
    }
}

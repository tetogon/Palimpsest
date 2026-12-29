package app.palimpsest

import android.content.Context
import app.palimpsest.ffi.Session
import app.palimpsest.ui.Fonts
import app.palimpsest.ui.LoadedFont
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.io.File

/**
 * Which theme is on: the open vault's own, kept inside it with its fonts (spec §10), or the
 * whole app's, in the ordinary settings. The unlock screen always wears the app's: nothing
 * outside the vaults tells that one of them looks different, or that there is one.
 */
class Themes(context: Context, private val settings: AppSettings, private val session: () -> Session?) {
    /**
     * [own]: the open vault has a theme of its own. [fonts]: files a theme can use here, the
     * vault's first; a vault's are all in only after [load] with `all`.
     */
    class State(val css: String, val own: Boolean, val fonts: List<LoadedFont>)

    /** [fonts] by id; null for one that would not load, so it is not tried again. */
    private class Vault(val session: Session, val css: String?, val fonts: Map<String, LoadedFont?>)

    private val dir = File(context.filesDir, "fonts")
    private var appFonts: List<LoadedFont> = dir.listFiles().orEmpty().sortedBy { it.name }.mapNotNull { f -> Fonts.of(f)?.let { LoadedFont(f.name, null, it) } }
    private var vault: Vault? = null
    private val _state = MutableStateFlow(now())
    val state: StateFlow<State> = _state

    private fun appCss() = settings.values.value.let { if (it.customTheme) it.themeCss else "" }

    private fun now(): State {
        val own = vault?.fonts?.values?.filterNotNull().orEmpty()
        return State(vault?.css ?: appCss(), vault?.css != null, own + appFonts.filter { f -> own.none { it.cssName.equals(f.cssName, true) } })
    }

    /** The app's theme was changed in the settings. */
    @Synchronized
    fun refresh() {
        _state.value = now()
    }

    /**
     * Reads the vault's theme and the fonts it names ([all]: every font, for the editor). Cheap
     * when nothing changed, so it is called whenever the vault may have been synced.
     */
    fun load(s: Session, all: Boolean = false) {
        val css = s.theme()
        val list = s.fonts()
        val have = synchronized(this) { vault?.takeIf { it.session === s } }
        val text = css ?: appCss()
        val fonts = LinkedHashMap<String, LoadedFont?>()
        var changed = have == null || have.css != css
        for (f in list) {
            if (have != null && f.attachmentId in have.fonts) {
                fonts[f.attachmentId] = have.fonts[f.attachmentId]
            } else if (all || names(text, f.name)) {
                changed = true
                val bytes = runCatching { s.attachmentData(f.attachmentId) }.getOrNull()
                fonts[f.attachmentId] = bytes?.let(Fonts::of)?.let { LoadedFont(f.name, f.attachmentId, it) }
                bytes?.fill(0)
            }
        }
        if (!changed && fonts.size == have?.fonts?.size) return
        synchronized(this) {
            // Locked meanwhile: the unlock screen must not get this vault's look.
            if (session() !== s) return
            vault = Vault(s, css, fonts)
            _state.value = now()
        }
    }

    /** The vault was locked or deleted. */
    @Synchronized
    fun close() {
        vault = null
        _state.value = now()
    }

    /** Null [css]: the vault goes with the app's theme again. */
    fun saveForVault(s: Session, css: String?) {
        // What it names of the app's fonts goes along, so that it looks the same on another phone.
        if (css != null) {
            val has = s.fonts().map { it.name.lowercase() }
            for (f in synchronized(this) { appFonts }) {
                if (Fonts.fromMemory && names(css, f.cssName) && f.cssName.lowercase() !in has) s.addFont(f.cssName, File(dir, f.cssName).readBytes())
            }
        }
        s.setTheme(css)
        load(s)
    }

    /** The open vault's fonts [css] names, for the whole app too; its text goes to the settings. */
    fun fontsForApp(s: Session, css: String) {
        for (f in s.fonts()) {
            if (!names(css, f.name) || synchronized(this) { appFonts.any { it.cssName.equals(f.name, true) } }) continue
            keep(f.name, s.attachmentData(f.attachmentId))
        }
    }

    /** Into the vault [s], or for the whole app when null. Null if the phone cannot read it as a font. */
    fun addFont(s: Session?, fileName: String, bytes: ByteArray): LoadedFont? {
        val name = Fonts.nameFor(fileName, _state.value.fonts.map { it.cssName } + s?.fonts()?.map { it.name }.orEmpty())
        if (s == null) return keep(name, bytes)
        Fonts.of(bytes) ?: return null
        val id = s.addFont(name, bytes).attachmentId
        load(s, all = true)
        return _state.value.fonts.firstOrNull { it.id == id }
    }

    fun removeFont(s: Session?, font: LoadedFont) {
        if (font.id != null) {
            s?.removeFont(font.id)
            s?.let { load(it, all = true) }
        } else {
            File(dir, font.cssName).delete()
            synchronized(this) {
                appFonts = appFonts - font
                _state.value = now()
            }
        }
    }

    private fun keep(name: String, bytes: ByteArray): LoadedFont? {
        dir.mkdirs()
        // The name came from a vault or a file: nothing in it may lead out of the folder.
        val file = File(dir, name)
        require(file.name == name && name != "." && name != "..")
        file.writeBytes(bytes)
        val font = Fonts.of(file)?.let { LoadedFont(name, null, it) }
        if (font == null) file.delete() else synchronized(this) {
            appFonts = (appFonts.filter { it.cssName != name } + font).sortedBy { it.cssName }
            _state.value = now()
        }
        return font
    }

    private fun names(css: String, font: String) = css.contains(font, ignoreCase = true)
}

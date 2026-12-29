package app.palimpsest

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * App-wide settings, stored outside every vault. Allowed by spec §10 because they are the
 * same whatever vault is open and say nothing about how many vaults exist.
 */
class AppSettings(context: Context) {
    enum class ThemeMode { SYSTEM, LIGHT, DARK }

    /** Order of notes and to-dos; the diary is always by date. Pinned notes come first. */
    enum class SortOrder { UPDATED, CREATED, TITLE }

    /** How the to-do section shows its tasks. */
    enum class TodoView { LIST, TODAY, CALENDAR, BOARD }

    data class Values(
        val theme: ThemeMode = ThemeMode.SYSTEM,
        /**
         * The whole app's theme ([app.palimpsest.ui.ThemeCss]): the unlock screen's and every
         * vault's without one of its own ([Themes]).
         */
        val customTheme: Boolean = false,
        val themeCss: String = "",
        val sort: SortOrder = SortOrder.UPDATED,
        val lockOnScreenOff: Boolean = true,
        /** 0 = never. */
        val idleLockMinutes: Int = 5,
        /** 0 = immediately, [NEVER] = only on screen off, idle or by hand. */
        val backgroundLockSeconds: Int = 60,
        /** Clear the clipboard [ClipboardGuard.CLEAR_AFTER_MS] after copying from an entry. */
        val clearClipboard: Boolean = true,
        /** Disable copy and cut in entries altogether. */
        val blockCopy: Boolean = false,
        /** Ask keyboards not to learn from what is typed (password fields always do). */
        val incognitoKeyboard: Boolean = true,
        /** Hide Markdown markers (`**`, `#`, …) in the editor except on the line being edited. */
        val hideMarkdown: Boolean = true,
        /** Let the system take screenshots and record the screen (FLAG_SECURE off). */
        val allowScreenshots: Boolean = false,
        /** A horizontal swipe on the list switches between notes, diary and to-do. */
        val swipeSections: Boolean = true,
        /** The diary shows a month calendar instead of the timeline. */
        val diaryCalendar: Boolean = false,
        val todoView: TodoView = TodoView.LIST,
        /** Notes and their folders in one tree of rows, as in a file manager, instead of cards. */
        val notesTree: Boolean = false,
        /** Shaking the phone locks the vault at once (while the app is open). */
        val shakeLock: Boolean = false,
        /** Volume down pressed twice quickly locks the vault at once (while the app is open). */
        val volumeLock: Boolean = false,
        /**
         * The document this phone syncs the container with (spec §7.3), granted through the
         * system file picker. Per device, like the grant itself, and not in any vault: the
         * system keeps the grant outside the vaults anyway, and sync needs no password.
         */
        val syncUri: String? = null,
        /** The document's name as the picker showed it, so the row never falls back to a raw URI. */
        val syncName: String? = null,
    )

    private val prefs = context.getSharedPreferences("app", Context.MODE_PRIVATE)

    private val _values = MutableStateFlow(
        Values(
            theme = runCatching { ThemeMode.valueOf(prefs.getString(THEME, null) ?: "") }.getOrDefault(ThemeMode.SYSTEM),
            customTheme = prefs.getBoolean(CUSTOM_THEME, false),
            themeCss = prefs.getString(THEME_CSS, null).orEmpty(),
            sort = runCatching { SortOrder.valueOf(prefs.getString(SORT, null) ?: "") }.getOrDefault(SortOrder.UPDATED),
            lockOnScreenOff = prefs.getBoolean(SCREEN_OFF, true),
            idleLockMinutes = prefs.getInt(IDLE, 5),
            backgroundLockSeconds = prefs.getInt(BACKGROUND, 60),
            clearClipboard = prefs.getBoolean(CLEAR_CLIPBOARD, true),
            blockCopy = prefs.getBoolean(BLOCK_COPY, false),
            incognitoKeyboard = prefs.getBoolean(INCOGNITO_KEYBOARD, true),
            hideMarkdown = prefs.getBoolean(HIDE_MARKDOWN, true),
            allowScreenshots = prefs.getBoolean(SCREENSHOTS, false),
            swipeSections = prefs.getBoolean(SWIPE, true),
            diaryCalendar = prefs.getBoolean(DIARY_CALENDAR, false),
            todoView = runCatching { TodoView.valueOf(prefs.getString(TODO_VIEW, null) ?: "") }.getOrDefault(TodoView.LIST),
            notesTree = prefs.getBoolean(NOTES_TREE, false),
            shakeLock = prefs.getBoolean(SHAKE_LOCK, false),
            volumeLock = prefs.getBoolean(VOLUME_LOCK, false),
            syncUri = prefs.getString(SYNC_URI, null),
            syncName = prefs.getString(SYNC_NAME, null),
        ),
    )
    val values: StateFlow<Values> = _values

    fun update(v: Values) {
        prefs.edit()
            .putString(THEME, v.theme.name)
            .putBoolean(CUSTOM_THEME, v.customTheme)
            .putString(THEME_CSS, v.themeCss)
            .putString(SORT, v.sort.name)
            .putBoolean(SCREEN_OFF, v.lockOnScreenOff)
            .putInt(IDLE, v.idleLockMinutes)
            .putInt(BACKGROUND, v.backgroundLockSeconds)
            .putBoolean(CLEAR_CLIPBOARD, v.clearClipboard)
            .putBoolean(BLOCK_COPY, v.blockCopy)
            .putBoolean(INCOGNITO_KEYBOARD, v.incognitoKeyboard)
            .putBoolean(HIDE_MARKDOWN, v.hideMarkdown)
            .putBoolean(SCREENSHOTS, v.allowScreenshots)
            .putBoolean(SWIPE, v.swipeSections)
            .putBoolean(DIARY_CALENDAR, v.diaryCalendar)
            .putString(TODO_VIEW, v.todoView.name)
            .putBoolean(NOTES_TREE, v.notesTree)
            .putBoolean(SHAKE_LOCK, v.shakeLock)
            .putBoolean(VOLUME_LOCK, v.volumeLock)
            .putString(SYNC_URI, v.syncUri)
            .putString(SYNC_NAME, v.syncName)
            .apply()
        _values.value = v
    }

    companion object {
        val IDLE_OPTIONS = listOf(1, 5, 15, 0)
        const val NEVER = -1
        val BACKGROUND_OPTIONS = listOf(0, 60, 300, 900, 3600, 4 * 3600, 24 * 3600, NEVER)
        private const val THEME = "theme"
        private const val CUSTOM_THEME = "custom_theme"
        private const val THEME_CSS = "theme_css"
        private const val SORT = "sort"
        private const val SCREEN_OFF = "lock_on_screen_off"
        private const val IDLE = "idle_lock_minutes"
        private const val BACKGROUND = "background_lock_seconds"
        private const val CLEAR_CLIPBOARD = "clear_clipboard"
        private const val BLOCK_COPY = "block_copy"
        private const val INCOGNITO_KEYBOARD = "incognito_keyboard"
        private const val HIDE_MARKDOWN = "hide_markdown"
        private const val SCREENSHOTS = "allow_screenshots"
        private const val SWIPE = "swipe_sections"
        private const val DIARY_CALENDAR = "diary_calendar"
        private const val TODO_VIEW = "todo_view"
        private const val NOTES_TREE = "notes_tree"
        private const val SHAKE_LOCK = "shake_lock"
        private const val VOLUME_LOCK = "volume_lock"
        private const val SYNC_URI = "sync_uri"
        private const val SYNC_NAME = "sync_name"
    }
}

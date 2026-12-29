package app.palimpsest.ui

import android.text.Editable
import android.text.Spanned
import android.text.style.BackgroundColorSpan
import android.text.style.ForegroundColorSpan
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.palimpsest.R
import app.palimpsest.ui.ThemeCss.Part
import kotlinx.coroutines.launch

/**
 * A theme made by tapping what is to change in the preview and choosing how in the panel below
 * it ([ThemeControls]) or, behind a button, as CSS ([ThemeCss]): two ways to the same text.
 * With a vault open ([forVault]) it is that vault's, otherwise the unlock screen's and that of
 * every vault without one of its own ([app.palimpsest.Themes]). The page itself always keeps
 * the app's own colours, so a theme gone wrong can be repaired here. What is changed waits in
 * the view model: a lock or a trip to the file picker loses nothing.
 */
@Composable
fun ThemeScreen(ui: UiState, forVault: Boolean, vm: AppViewModel, onBack: () -> Unit) {
    PalimpsestTheme(ui.appSettings.theme.isDark(), css = "") {
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) { ThemePage(ui, forVault, vm, onBack) }
    }
}

private enum class ThemeDialog { HELP, LEAVE, JOIN, DROP }

/** The panel's page for fonts; the others go by the colour they are about. */
private const val FONTS = "font"

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ThemePage(ui: UiState, forVault: Boolean, vm: AppViewModel, onBack: () -> Unit) {
    val context = LocalContext.current
    val saved by vm.theme.collectAsStateWithLifecycle()
    val draft by vm.themeDraft.collectAsStateWithLifecycle()
    val css = draft ?: saved.css
    val changed = css != saved.css
    val fonts = saved.fonts
    var dialog by remember { mutableStateOf<ThemeDialog?>(null) }
    /** A ready-made theme about to replace what is written. */
    var replaceWith by remember { mutableStateOf<String?>(null) }
    var menu by remember { mutableStateOf(false) }
    val systemDark = ui.appSettings.theme.isDark()
    var dark by rememberSaveable(systemDark) { mutableStateOf(systemDark) }
    /** The CSS itself instead of the panel. */
    var code by rememberSaveable { mutableStateOf(false) }
    var element by rememberSaveable { mutableStateOf(ThemeElement.APP) }
    /** What of [element] the panel shows: null all of it, a colour's name, or [FONTS]. */
    var page by rememberSaveable { mutableStateOf<String?>(null) }

    val snackbar = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    val standard = {
        vm.standardTheme(forVault) { undo ->
            scope.launch {
                val answer = snackbar.showSnackbar(context.getString(R.string.theme_standard_done), context.getString(R.string.undo), duration = SnackbarDuration.Long)
                if (answer == SnackbarResult.ActionPerformed) undo()
            }
        }
    }
    LaunchedEffect(Unit) { vm.loadFonts() }
    val message = ui.info ?: ui.error
    LaunchedEffect(message) {
        if (message != null) {
            Toast.makeText(context, message, Toast.LENGTH_LONG).show()
            vm.clearMessages()
        }
    }
    val openFile = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> uri?.let(vm::openTheme) }
    val saveFile = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/css")) { uri -> uri?.let { vm.exportTheme(it, css) } }

    val save = { vm.saveTheme(css, forVault) }
    val leave = { if (changed) dialog = ThemeDialog.LEAVE else { vm.editTheme(null); onBack() } }
    BackHandler {
        when {
            code -> code = false
            page != null -> page = null
            element != ThemeElement.APP -> element = ThemeElement.APP
            else -> leave()
        }
    }

    val base = baseColors()
    val sheet = remember(css) { ThemeCss.parse(css) }
    val problems = remember(sheet, base, fonts) {
        (sheet.problems + dress(sheet, false, base, fonts).problems + dress(sheet, true, base, fonts).problems).distinct().sortedBy { it.line }
    }
    val mode = if (sheet.hasModes) dark else systemDark
    val dressed = remember(sheet, mode, base, fonts) { dress(sheet, mode, base, fonts) }
    val edit = { to: String -> if (to.length <= ThemeCss.MAX_LENGTH) vm.editTheme(to) }

    val splitUp = {
        // The other side starts as the opposite of this one, where this one is set at all.
        val set = ThemeCss.values(sheet, mode).colors.keys
        val night = dressed.scheme.let { it.background.luminance() > it.onBackground.luminance() }
        val based = "--background" in set || "--text" in set
        edit(ThemeEdit.split(css, if (based) night else true, if (based) opposite(night, dressed.scheme.primary, set) else emptyList()))
        dark = if (based) night else true
    }

    Scaffold(
        snackbarHost = { SnackbarHost(snackbar) },
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text(stringResource(R.string.theme_own), maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(
                            stringResource(if (forVault) R.string.theme_for_vault else R.string.theme_for_app),
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1, overflow = TextOverflow.Ellipsis,
                        )
                    }
                },
                navigationIcon = { IconButton(onClick = leave) { Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(R.string.back)) } },
                actions = {
                    if (changed) TextButton(onClick = save, enabled = !ui.busy) { Text(stringResource(R.string.save)) }
                    IconButton(onClick = { code = !code }) {
                        if (code) Icon(PaletteIcon, stringResource(R.string.theme_visual)) else Icon(CodeIcon, stringResource(R.string.theme_code))
                    }
                    Box {
                        IconButton(onClick = { menu = true }) { Icon(Icons.Filled.MoreVert, stringResource(R.string.more)) }
                        DropdownMenu(menu, onDismissRequest = { menu = false }) {
                            @Composable
                            fun item(text: Int, enabled: Boolean = true, onClick: () -> Unit) =
                                DropdownMenuItem(text = { Text(stringResource(text)) }, enabled = enabled, onClick = { menu = false; onClick() })
                            if (sheet.hasModes) item(R.string.theme_unsplit) { dialog = ThemeDialog.JOIN } else item(R.string.theme_split) { splitUp() }
                            if (forVault) {
                                item(R.string.theme_everywhere) { vm.useThemeEverywhere(css) }
                                if (saved.own) item(R.string.theme_drop) { dialog = ThemeDialog.DROP }
                            }
                            item(R.string.theme_open) { openFile.launch(arrayOf("*/*")) }
                            item(R.string.theme_export, css.isNotBlank()) { saveFile.launch("theme.css") }
                            if (code) item(R.string.theme_help) { dialog = ThemeDialog.HELP }
                        }
                    }
                },
            )
        },
    ) { padding ->
        BoxWithConstraints(Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding).imePadding()) {
            // The keyboard is up, or the phone lies on its side: the lower half comes first.
            val tall = maxHeight > 460.dp
            val panel = when {
                code -> if (tall) maxHeight * 0.68f else (maxHeight - 110.dp).coerceAtLeast(150.dp)
                tall -> (maxHeight * 0.46f).coerceIn(290.dp, 400.dp)
                else -> (maxHeight - 110.dp).coerceAtLeast(200.dp)
            }.coerceAtMost(maxHeight)
            Column(Modifier.fillMaxSize()) {
                Box(Modifier.weight(1f).fillMaxWidth()) {
                    PalimpsestTheme(mode, css, fonts) {
                        Preview(element.takeIf { !code }) {
                            if (!code) {
                                element = it
                                page = null
                            }
                        }
                    }
                    if (sheet.hasModes) FilledTonalIconButton(onClick = { dark = !dark }, modifier = Modifier.align(Alignment.TopEnd).padding(8.dp)) {
                        Icon(if (dark) MoonIcon else SunIcon, stringResource(if (dark) R.string.theme_dark else R.string.theme_light))
                    }
                }
                Surface(
                    shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp), color = MaterialTheme.colorScheme.surfaceContainer,
                    modifier = Modifier.fillMaxWidth().height(panel),
                ) {
                    if (code) {
                        Column(Modifier.padding(horizontal = 16.dp)) {
                            problems.firstOrNull()?.let { p ->
                                val more = if (problems.size > 1) "  " + stringResource(R.string.theme_more_problems, problems.size - 1) else ""
                                Text(
                                    stringResource(p.reason.text, p.line, p.what) + more, Modifier.padding(top = 12.dp),
                                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error, maxLines = 2,
                                )
                            }
                            val colors = MaterialTheme.colorScheme
                            val ink = remember(colors) { CssInk(colors.outline.toArgb(), colors.primary.toArgb()) }
                            SecureTextField(
                                css, { vm.editTheme(it.take(ThemeCss.MAX_LENGTH)) }, stringResource(R.string.theme_css_hint),
                                Modifier.fillMaxSize(), singleLine = false, textSizeSp = 14f, plain = true, code = true, decorate = ink::apply,
                            )
                        }
                        return@Surface
                    }
                    val handle = remember(element, css, mode, dressed, fonts) { ThemeHandle(element, css, mode, dressed, fonts, edit) }
                    val color = handle.colors.firstOrNull { it.name == page }
                    Column {
                        PanelHead(
                            when {
                                color != null -> stringResource(color.label)
                                page == FONTS -> stringResource(R.string.theme_p_font)
                                else -> stringResource(element.label)
                            },
                            onBack = when {
                                page != null -> ({ page = null })
                                element != ThemeElement.APP -> ({ element = ThemeElement.APP })
                                else -> null
                            },
                            onReset = when {
                                color != null -> ({ handle.reset(color.name) }).takeIf { color.value != null }
                                page == null && element == ThemeElement.APP -> standard.takeIf { css.isNotBlank() }
                                page == null && handle.touched -> ({ handle.reset(*handle.part!!.properties.filter { it != "border" }.toTypedArray()) })
                                else -> null
                            },
                            resetLabel = if (page == null && element == ThemeElement.APP) R.string.theme_standard else R.string.theme_reset,
                        ) {
                            if (color != null) ColorCode(color.value ?: color.own, Modifier.width(124.dp)) { handle.set(color.name, ThemeCss.hex(it)) }
                        }
                        Column(Modifier.weight(1f).verticalScroll(key(element, page) { rememberScrollState() })) {
                            when {
                                color != null -> key(color.name) { ColorPicker(color.value ?: color.own, handle.near) { handle.set(color.name, ThemeCss.hex(it)) } }
                                page == FONTS -> FontPage(
                                    handle, fonts, mine = { (it.id != null) == forVault },
                                    onAdd = { uri, then -> vm.addFont(uri, forVault, then) }, onRemove = vm::removeFont,
                                )
                                else -> {
                                    if (element == ThemeElement.APP) {
                                        Complaint(problems, dressed) { code = true }
                                        ReadyThemes(css, base) { if (css.isBlank() || READY_THEMES.any { r -> r.second == css }) vm.editTheme(it) else replaceWith = it }
                                    }
                                    ThemeControls(handle, onColor = { page = it }, onFont = { page = FONTS })
                                }
                            }
                            Spacer(Modifier.navigationBarsPadding().height(12.dp))
                        }
                    }
                }
            }
        }
    }

    @Composable
    fun ask(text: Int, confirm: Int, onDismiss: () -> Unit = { dialog = null }, dismiss: Int = R.string.cancel, onNo: () -> Unit = onDismiss, onYes: () -> Unit) = AlertDialog(
        onDismissRequest = onDismiss,
        text = { Text(stringResource(text), style = MaterialTheme.typography.bodyLarge) },
        confirmButton = { TextButton(onClick = { onDismiss(); onYes() }) { Text(stringResource(confirm)) } },
        dismissButton = { TextButton(onClick = { onDismiss(); onNo() }) { Text(stringResource(dismiss)) } },
    )
    when (dialog) {
        ThemeDialog.HELP -> AlertDialog(
            onDismissRequest = { dialog = null },
            title = { Text(stringResource(R.string.theme_help)) },
            text = { Text(stringResource(R.string.theme_help_text), Modifier.verticalScroll(rememberScrollState()), style = MaterialTheme.typography.bodyMedium) },
            confirmButton = { TextButton(onClick = { dialog = null }) { Text(stringResource(R.string.close)) } },
        )
        ThemeDialog.LEAVE -> ask(R.string.theme_unsaved, R.string.save, dismiss = R.string.theme_discard, onNo = { vm.editTheme(null); onBack() }) { save(); onBack() }
        ThemeDialog.JOIN -> ask(if (mode) R.string.theme_join_dark else R.string.theme_join_light, R.string.theme_join) { edit(ThemeEdit.join(css, keep = mode)) }
        ThemeDialog.DROP -> ask(R.string.theme_drop_text, R.string.theme_drop) { vm.dropVaultTheme() }
        null -> Unit
    }
    replaceWith?.let { ready ->
        ask(R.string.theme_replace, R.string.theme_replace_button, onDismiss = { replaceWith = null }) { vm.editTheme(ready) }
    }
}

/** What the panel is about, a way back and a way to undo it all. */
@Composable
private fun PanelHead(title: String, onBack: (() -> Unit)?, onReset: (() -> Unit)?, resetLabel: Int, extra: @Composable () -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(start = if (onBack == null) 20.dp else 4.dp, end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        if (onBack != null) IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(R.string.back)) }
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (onBack == null) Text(stringResource(R.string.theme_tap_hint), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (onReset != null) TextButton(onClick = onReset) { Text(stringResource(resetLabel)) }
        extra()
    }
}

/** At most one line: a colour that had to be replaced, or that the CSS has mistakes. */
@Composable
private fun Complaint(problems: List<ThemeCss.Problem>, dressed: Dressed, onCode: () -> Unit) {
    val mistakes = problems.count { it.reason != ThemeCss.Reason.UNREADABLE }
    val faint = dressed.problems.firstOrNull { it.reason == ThemeCss.Reason.UNREADABLE }
    val text = when {
        faint != null -> stringResource(R.string.theme_unreadable_color, themeColorLabel(faint.what)?.let { stringResource(it) } ?: faint.what)
        mistakes > 0 -> stringResource(R.string.theme_mistakes, mistakes)
        else -> return
    }
    Text(
        text, Modifier.let { if (faint == null) it.clickable(onClick = onCode) else it }.padding(horizontal = 20.dp, vertical = 6.dp),
        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error,
    )
}

/** Colours to start the [night] (or day) side with; what goes by the background is worked out anew. */
private fun opposite(night: Boolean, accent: Color, set: Set<String>): List<Pair<String, String>> = listOf(
    "--background" to ThemeCss.hex(lerp(if (night) Color(0xFF121212) else Color.White, accent, 0.05f)),
    "--text" to if (night) "#e6e6e6" else "#1e1e1e",
) + listOf("--muted", "--surface", "--surface-high", "--border", "--accent-soft").filter { it in set }.map { it to "initial" }

private val ThemeCss.Reason.text: Int
    get() = when (this) {
        ThemeCss.Reason.SYNTAX -> R.string.theme_bad_syntax
        ThemeCss.Reason.SELECTOR -> R.string.theme_bad_selector
        ThemeCss.Reason.PROPERTY -> R.string.theme_bad_property
        ThemeCss.Reason.VALUE -> R.string.theme_bad_value
        ThemeCss.Reason.UNREADABLE -> R.string.theme_unreadable
        ThemeCss.Reason.FONT -> R.string.theme_bad_font
    }

/** The ready-made themes, each in its own colours. A tap puts its text into the editor. */
@Composable
private fun ReadyThemes(current: String, base: (Boolean) -> androidx.compose.material3.ColorScheme, onPick: (String) -> Unit) {
    val dark = MaterialTheme.colorScheme.let { it.surface.luminance() < it.onSurface.luminance() }
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        for ((name, css) in READY_THEMES) {
            val scheme = remember(css, dark, base) { dress(ThemeCss.parse(css), dark, base).scheme }
            val shape = RoundedCornerShape(14.dp)
            Surface(
                shape = shape, color = scheme.background, contentColor = scheme.onBackground,
                border = if (css == current) BorderStroke(2.dp, MaterialTheme.colorScheme.primary) else BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                modifier = Modifier.clip(shape).clickable { onPick(css) },
            ) {
                Row(Modifier.padding(horizontal = 12.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.size(12.dp).background(scheme.primary, CircleShape))
                    Spacer(Modifier.width(8.dp))
                    Text(stringResource(name), style = MaterialTheme.typography.labelLarge)
                }
            }
        }
    }
}

/** A bit of everything a theme can change, drawn with the app's own parts; a tap picks one. */
@Composable
private fun Preview(selected: ThemeElement?, onSelect: (ThemeElement) -> Unit) {
    val scheme = MaterialTheme.colorScheme

    /** What is being changed has a line around it. */
    @Composable
    fun pick(e: ThemeElement, modifier: Modifier = Modifier, content: @Composable () -> Unit) {
        val shape = RoundedCornerShape(10.dp)
        Box(
            modifier.clip(shape).clickable { onSelect(e) }
                .then(if (e == selected) Modifier.border(2.dp, scheme.primary, shape) else Modifier).padding(5.dp),
        ) { content() }
    }

    /** One line of Markdown, as an entry shows it. */
    @Composable
    fun line(e: ThemeElement, before: String, after: String = "", text: String = stringResource(e.label), modifier: Modifier = Modifier.fillMaxWidth()) =
        pick(e, modifier) { MarkdownText(before + text + after, onToggleTask = {}, onLink = { onSelect(e) }) }

    Surface(color = scheme.background, modifier = Modifier.fillMaxSize()) {
        Column(
            Modifier.clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) { onSelect(ThemeElement.APP) }
                .verticalScroll(rememberScrollState()).padding(horizontal = 12.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                pick(ThemeElement.CARD, Modifier.weight(1f)) { SampleBox(ThemeElement.CARD) }
                pick(ThemeElement.BUTTON) {
                    val button = look[Part.BUTTON]
                    Surface(
                        shape = button.shape(16.dp), color = button.background ?: scheme.primary,
                        contentColor = button.text(scheme.onPrimary) ?: scheme.onPrimary, border = button.stroke(),
                    ) { Text(stringResource(R.string.unlock), Modifier.padding(horizontal = 16.dp, vertical = 12.dp), style = MaterialTheme.typography.titleSmall) }
                }
                // Room for the button that switches light and dark.
                Spacer(Modifier.width(44.dp))
            }
            Themed(Part.NOTE) {
                Surface(color = MaterialTheme.colorScheme.surface, contentColor = LocalContentColor.current) {
                    Column(Modifier.fillMaxWidth()) {
                        pick(ThemeElement.TITLE, Modifier.fillMaxWidth()) {
                            Text(stringResource(R.string.theme_sample_title), style = look[Part.TITLE].on(MaterialTheme.typography.headlineMedium))
                        }
                        pick(ThemeElement.TAG) {
                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                TagChip(stringResource(R.string.tag).lowercase(), onClick = { onSelect(ThemeElement.TAG) })
                                TagChip(stringResource(R.string.tag).lowercase(), selected = true, onClick = { onSelect(ThemeElement.TAG) })
                            }
                        }
                        line(ThemeElement.NOTE, "", text = stringResource(R.string.theme_sample_note))
                        line(ThemeElement.H1, "# ")
                        line(ThemeElement.H2, "## ")
                        line(ThemeElement.H3, "### ")
                        Row {
                            line(ThemeElement.LINK, "[", "](x)", modifier = Modifier.weight(1f))
                            line(ThemeElement.CODE, "`", "`", modifier = Modifier.weight(1f))
                        }
                        Row {
                            line(ThemeElement.STRONG, "**", "**", modifier = Modifier.weight(1f))
                            line(ThemeElement.EM, "*", "*", modifier = Modifier.weight(1f))
                        }
                        line(ThemeElement.QUOTE, "> ")
                    }
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                pick(ThemeElement.FOLDER, Modifier.weight(1f)) { SampleBox(ThemeElement.FOLDER) }
                pick(ThemeElement.INPUT, Modifier.weight(1f)) { SampleBox(ThemeElement.INPUT) }
            }
        }
    }
}

/** A card, a folder or a field, as the lists and forms draw them. */
@Composable
private fun SampleBox(what: ThemeElement) {
    val part = what.part ?: return
    val style = look[part]
    Themed(part) {
        val scheme = MaterialTheme.colorScheme
        Surface(
            shape = style.shape(16.dp),
            color = style.background ?: when (what) {
                ThemeElement.FOLDER -> scheme.surfaceContainerLow
                ThemeElement.INPUT -> scheme.surfaceContainerHigh
                else -> Color.Transparent
            },
            border = style.stroke(if (what == ThemeElement.INPUT) null else BorderStroke(1.dp, scheme.outlineVariant)),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Row(Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                when (what) {
                    ThemeElement.INPUT -> Text(stringResource(R.string.search_hint), color = scheme.onSurfaceVariant, style = MaterialTheme.typography.bodyLarge, maxLines = 1)
                    ThemeElement.FOLDER -> {
                        Icon(FolderIcon, null, Modifier.size(24.dp), tint = scheme.primary)
                        Text(stringResource(R.string.theme_sample_folder), style = MaterialTheme.typography.titleMedium, maxLines = 1)
                    }
                    else -> Column {
                        Text(stringResource(R.string.theme_sample_card), style = MaterialTheme.typography.titleMedium, maxLines = 1)
                        Text(stringResource(R.string.theme_sample_preview), style = MaterialTheme.typography.bodyMedium, color = scheme.onSurfaceVariant, maxLines = 1)
                    }
                }
            }
        }
    }
}

/** Colours the CSS while it is typed: comments fade, names stand out, a colour shows itself. */
private class CssInk(private val comment: Int, private val name: Int) {
    private class Ink(color: Int) : ForegroundColorSpan(color)
    private class Swatch(color: Int) : BackgroundColorSpan(color)

    fun apply(e: Editable) {
        e.getSpans(0, e.length, Ink::class.java).forEach(e::removeSpan)
        e.getSpans(0, e.length, Swatch::class.java).forEach(e::removeSpan)
        fun span(what: Any, r: IntRange) = e.setSpan(what, r.first, r.last + 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        for (m in NAME.findAll(e)) span(Ink(name), m.range)
        for (m in COLOR.findAll(e)) {
            val c = ThemeCss.color(m.value)?.takeIf { it.alpha > 0.5f }?.copy(alpha = 1f) ?: continue
            span(Swatch(c.toArgb()), m.range)
            span(Ink((if (c.luminance() > 0.18f) Color.Black else Color.White).toArgb()), m.range)
        }
        var at = e.indexOf("/*")
        while (at >= 0) {
            val end = e.indexOf("*/", at + 2).let { if (it < 0) e.length else it + 2 }
            e.getSpans(at, end, Ink::class.java).forEach(e::removeSpan)
            e.getSpans(at, end, Swatch::class.java).forEach(e::removeSpan)
            span(Ink(comment), at until end)
            at = e.indexOf("/*", end)
        }
    }

    private companion object {
        val NAME = Regex("(?<![\\w-])[\\w-]++(?=\\s*+:)")
        val COLOR = Regex("#[0-9a-fA-F]{3,8}\\b|\\b(?:rgb|hsl)a?\\([^()\\n]*\\)")
    }
}

// ---- Ready-made themes ------------------------------------------------------------------------

private val READY_THEMES: List<Pair<Int, String>> = listOf(
    R.string.theme_paper to """
        :root {
          --background: #f6efe0;
          --text: #3b2f24;
          --accent: #a4501f;
          --surface: #efe5d0;
          --border: #d8c8a8;
          --radius: 8px;
        }

        .note { line-height: 1.7; }
        blockquote { color: #7a6650; }

        @media (prefers-color-scheme: dark) {
          :root {
            --background: #241d16;
            --text: #e6d8c0;
            --accent: #e0935a;
            --surface: #2e261d;
            --border: #4a3d2e;
          }
          blockquote { color: #b39c7f; }
        }
    """,
    R.string.theme_black to """
        :root {
          --background: #000000;
          --text: #e4e4e4;
          --accent: #8ab4f8;
          --surface: #0d0d0d;
          --surface-high: #1a1a1a;
          --border: #2a2a2a;
        }
    """,
    R.string.theme_frost to """
        :root {
          --background: #eceff4;
          --text: #2e3440;
          --accent: #4a6d9c;
          --second: #8a5a83;
          --surface: #e2e7ef;
          --font: sans-serif;
        }

        @media (prefers-color-scheme: dark) {
          :root {
            --background: #2e3440;
            --text: #e5e9f0;
            --accent: #88c0d0;
            --second: #b48ead;
            --surface: #3b4252;
            --border: #4c566a;
          }
        }
    """,
    R.string.theme_terminal to """
        :root {
          --background: #0a0f0a;
          --text: #7dff9b;
          --muted: #4fa866;
          --accent: #c6ff5e;
          --border: #1f4a2b;
          --radius: 0;
          --font: monospace;
        }

        .note { font-size: 15px; line-height: 1.5; }
        a { color: #5ee1ff; }
        .card { border: 1px solid var(--border); }
    """,
    R.string.theme_forest to """
        :root {
          --background: #f3f6ee;
          --text: #24331f;
          --accent: #3f7a3a;
          --second: #96702a;
          --surface: #e7eddd;
          --radius: 20px;
        }

        h1, h2, h3, .title { color: var(--accent); }

        @media (prefers-color-scheme: dark) {
          :root {
            --background: #161d14;
            --text: #dbe6d2;
            --accent: #93cf8a;
            --second: #dcb36a;
            --surface: #1f291c;
          }
        }
    """,
).map { (name, css) -> name to css.trimIndent() + "\n" }

/** For the tests: every ready-made theme must read without a complaint. */
internal val readyThemeTexts: List<String> get() = READY_THEMES.map { it.second }

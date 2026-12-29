package app.palimpsest.ui

import android.graphics.Typeface
import android.content.Intent
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.AddCircle
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.Create
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LargeTopAppBar
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.rememberTopAppBarState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import app.palimpsest.AppSettings
import app.palimpsest.R
import app.palimpsest.ui.ThemeCss.Part

@Composable
fun AppRoot(vm: AppViewModel = viewModel()) {
    val ui by vm.ui.collectAsStateWithLifecycle()
    // Messages for the screens without a place of their own (settings and unlock have one).
    val context = androidx.compose.ui.platform.LocalContext.current
    val quiet = ui.screen is Screen.EntryList || ui.screen is Screen.Editor || ui.screen is Screen.Trash || ui.screen is Screen.Graph
    val message = (ui.info ?: ui.error).takeIf { quiet }
    androidx.compose.runtime.LaunchedEffect(message, ui.messageArg) {
        if (message != null) {
            android.widget.Toast.makeText(context, context.getString(message, *listOfNotNull(ui.messageArg).toTypedArray()), android.widget.Toast.LENGTH_LONG).show()
            vm.clearMessages()
        }
    }
    // Every screen paints the themed background itself: no grey window behind black text.
    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        when (val screen = ui.screen) {
            Screen.Unlock -> {
                val biometrics by vm.biometricsOn.collectAsStateWithLifecycle()
                UnlockScreen(
                    ui.busy, ui.error, vm::unlock, vm::showCreate, vm::openAppSettings,
                    onBiometrics = if (biometrics) ({ vm.unlockWithBiometrics(context) }) else null,
                )
            }
            Screen.CreateVault -> {
                BackHandler(onBack = vm::showUnlock)
                CreateVaultScreen(ui.busy, ui.error, vm::createVault, vm::showUnlock)
            }
            Screen.EntryList -> HomeScreen(ui, vm)
            Screen.Trash -> TrashScreen(ui, vm)
            is Screen.Editor -> {
                BackHandler(onBack = vm::closeEditor)
                // A fresh editor for every opening, also when a link leads from entry to entry.
                key(screen.visit) { Themed(Part.NOTE) { EditorScreen(screen.draft, ui, vm) } }
            }
            is Screen.Graph -> {
                BackHandler(onBack = vm::closeGraph)
                GraphScreen(ui, vm)
            }
            Screen.Settings -> {
                BackHandler(onBack = vm::closeSettings)
                SettingsScreen(ui, withVault = true, vm, onBack = vm::closeSettings)
            }
            is Screen.AppPrefs -> {
                BackHandler(onBack = vm::closeAppSettings)
                SettingsScreen(ui, withVault = false, vm, onBack = vm::closeAppSettings)
            }
        }
    }
}

// ---- Building blocks ----------------------------------------------------------------------

private val FieldShape @Composable get() = look[Part.BUTTON].shape(16.dp)

/** Rounded tonal box around a [SecureTextField]: the look of the search bar, for forms. */
@Composable
private fun FieldBox(content: @Composable () -> Unit) {
    val style = look[Part.INPUT]
    Surface(
        shape = style.shape(16.dp),
        color = style.background ?: MaterialTheme.colorScheme.surfaceContainerHigh,
        border = style.stroke(),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Box(Modifier.heightIn(min = 56.dp).padding(start = 16.dp, end = 4.dp), contentAlignment = Alignment.CenterStart) {
            Themed(Part.INPUT, content = content)
        }
    }
}

@Composable
private fun PasswordBox(value: String, onChange: (String) -> Unit, @StringRes hint: Int, onDone: (() -> Unit)? = null) {
    FieldBox {
        SecureTextField(value, onChange, stringResource(hint), Modifier.fillMaxWidth(), password = true, plain = true, onDone = onDone)
    }
}

@Composable
private fun BigButton(@StringRes text: Int, onClick: () -> Unit, modifier: Modifier = Modifier.fillMaxWidth(), enabled: Boolean = true, danger: Boolean = false) {
    val style = look[Part.BUTTON]
    Button(
        onClick = onClick,
        enabled = enabled,
        shape = FieldShape,
        colors = if (danger) {
            ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error, contentColor = MaterialTheme.colorScheme.onError)
        } else {
            ButtonDefaults.buttonColors(
                containerColor = style.background ?: Color.Unspecified,
                contentColor = style.text(MaterialTheme.colorScheme.onPrimary) ?: Color.Unspecified,
            )
        },
        border = if (enabled) style.stroke() else null,
        modifier = modifier.height(56.dp),
    ) { Text(stringResource(text), style = MaterialTheme.typography.titleMedium) }
}

@Composable
private fun ErrorText(@StringRes error: Int?) {
    if (error != null) {
        Text(
            stringResource(error),
            color = MaterialTheme.colorScheme.error,
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
        )
    }
}

/** Centered, width-limited column for the unlock and create screens. */
@Composable
private fun FormPage(content: @Composable ColumnScope.() -> Unit) {
    Box(Modifier.fillMaxSize().systemBarsPadding().imePadding(), contentAlignment = Alignment.Center) {
        Column(
            Modifier.widthIn(max = 460.dp).fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 28.dp, vertical = 24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp),
            content = content,
        )
    }
}

@Composable
private fun Emblem() {
    Surface(shape = CircleShape, color = MaterialTheme.colorScheme.primaryContainer, modifier = Modifier.size(84.dp)) {
        Box(contentAlignment = Alignment.Center) {
            Icon(Icons.Filled.Lock, null, Modifier.size(38.dp), tint = MaterialTheme.colorScheme.onPrimaryContainer)
        }
    }
}

// ---- Unlock and create ---------------------------------------------------------------------

@Composable
private fun UnlockScreen(
    busy: Boolean,
    @StringRes error: Int?,
    onUnlock: (String, ByteArray?) -> Unit,
    onCreate: () -> Unit,
    onAppSettings: () -> Unit,
    /** Null when it is off. Only by a tap, never by itself: a vault just locked must not ask for a finger. */
    onBiometrics: (() -> Unit)?,
) {
    var password by remember { mutableStateOf("") }
    // Kept after a wrong attempt, so a mistyped password does not mean picking the file again.
    var keyfile by remember { mutableStateOf<Keyfile?>(null) }
    var reading by remember { mutableStateOf(false) }
    val submit: () -> Unit = {
        if (!busy && !reading && password.isNotEmpty()) {
            onUnlock(password, keyfile?.digest)
            password = ""
        }
    }
    Box(Modifier.fillMaxSize()) {
        FormPage {
            Emblem()
            Spacer(Modifier.height(4.dp))
            Text(stringResource(R.string.app_name), style = MaterialTheme.typography.displaySmall.copy(fontFamily = look.headingFont))
            Text(
                stringResource(R.string.unlock_subtitle),
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
            Spacer(Modifier.height(20.dp))
            PasswordBox(password, { password = it }, R.string.password, onDone = submit)
            KeyfileRow(keyfile, { keyfile = it }, enabled = !busy, onBusy = { reading = it })
            ErrorText(error)
            Spacer(Modifier.height(4.dp))
            if (busy) {
                Box(Modifier.height(56.dp), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
            } else {
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    BigButton(R.string.unlock, submit, Modifier.weight(1f), enabled = password.isNotEmpty() && !reading)
                    if (onBiometrics != null) {
                        FilledTonalIconButton(onClick = onBiometrics, shape = FieldShape, modifier = Modifier.size(56.dp)) {
                            Icon(FingerprintIcon, stringResource(R.string.bio_open), Modifier.size(28.dp))
                        }
                    }
                }
            }
            TextButton(onClick = onCreate, enabled = !busy) {
                Text(stringResource(R.string.new_vault), style = MaterialTheme.typography.titleSmall)
            }
            // Android 7 has no incognito flag keyboards must honour (it came with 8.0).
            if (android.os.Build.VERSION.SDK_INT < 26) {
                Spacer(Modifier.height(12.dp))
                Text(
                    stringResource(R.string.old_android_keyboard),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                )
            }
        }
        IconButton(
            onClick = onAppSettings,
            enabled = !busy,
            modifier = Modifier.align(Alignment.TopEnd).systemBarsPadding().padding(8.dp),
        ) { Icon(Icons.Filled.Settings, stringResource(R.string.app_settings), tint = MaterialTheme.colorScheme.onSurfaceVariant) }
    }
}

@Composable
private fun CreateVaultScreen(
    busy: Boolean,
    @StringRes error: Int?,
    onCreate: (String, String, ByteArray?) -> Unit,
    onBack: () -> Unit,
) {
    // Plain remember, not rememberSaveable: passwords must never land in a saved-state Bundle.
    var password by remember { mutableStateOf("") }
    var repeat by remember { mutableStateOf("") }
    var keyfile by remember { mutableStateOf<Keyfile?>(null) }
    var reading by remember { mutableStateOf(false) }
    Box(Modifier.fillMaxSize()) {
        FormPage {
            Emblem()
            Spacer(Modifier.height(4.dp))
            Text(stringResource(R.string.create_vault_title), style = MaterialTheme.typography.headlineMedium)
            Text(
                stringResource(R.string.create_vault_hint),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
            Spacer(Modifier.height(12.dp))
            PasswordBox(password, { password = it }, R.string.password)
            Column(Modifier.fillMaxWidth()) { PasswordStrengthMeter(password) }
            PasswordBox(repeat, { repeat = it }, R.string.repeat_password)
            if (password.isNotEmpty()) {
                Text(
                    stringResource(R.string.strength_note),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            KeyfileRow(keyfile, { keyfile = it }, canCreate = true, enabled = !busy, onBusy = { reading = it })
            if (keyfile != null) {
                Text(
                    stringResource(R.string.keyfile_note),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            ErrorText(error)
            Spacer(Modifier.height(4.dp))
            if (busy) {
                Box(Modifier.height(56.dp), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
            } else {
                BigButton(R.string.create, { if (!reading) onCreate(password, repeat, keyfile?.digest) }, enabled = password.isNotEmpty() && !reading)
            }
        }
        IconButton(onClick = onBack, modifier = Modifier.systemBarsPadding().padding(8.dp)) {
            Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(R.string.back))
        }
    }
}

// ---- Settings: app first, this vault below -------------------------------------------------

private const val REPO_URL = "https://github.com/tetogon/Palimpsest"

private enum class SettingsDialog { IDLE, BACKGROUND, CHANGE_PASSWORD, WIPE, RECLAIM, DELETE_VAULT, RESTORE, RESTORE_PASSWORD, IMPORT, EXPORT, MERGE, SYNC, MD_EXPORT, CRASH, INCOGNITO_OFF, BIOMETRICS }

/**
 * Without a vault open ([withVault] false, from the unlock screen) only what a new phone needs
 * and what gives nothing away: the theme, restoring, importing, help. The rest would let anyone
 * holding the phone weaken the protection unseen, copy the container or point the sync at a
 * file of their own. It stops a quick look, not someone who makes a vault of their own first
 * (threat model, R15).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SettingsScreen(ui: UiState, withVault: Boolean, vm: AppViewModel, onBack: () -> Unit) {
    var themePage by rememberSaveable { mutableStateOf(false) }
    if (themePage) return ThemeScreen(ui, forVault = withVault, vm, onBack = { themePage = false })
    val values = ui.appSettings
    val theme by vm.theme.collectAsStateWithLifecycle()
    val change = vm::updateAppSettings
    var dialog by remember { mutableStateOf<SettingsDialog?>(null) }
    val snackbar = remember { SnackbarHostState() }
    val context = LocalContext.current
    // The last crash report, if there is one (a few KB, read once).
    var crash by remember { mutableStateOf(app.palimpsest.CrashLog.read(context)) }
    val biometrics by vm.biometricsOn.collectAsStateWithLifecycle()
    val canBiometrics = remember { vm.biometricsSupport() != app.palimpsest.Biometrics.Support.NONE }
    val message = ui.info ?: ui.error
    LaunchedEffect(message) {
        if (message != null) {
            snackbar.showSnackbar(context.getString(message, *listOfNotNull(ui.messageArg).toTypedArray()))
            vm.clearMessages()
        }
    }
    val scroll = TopAppBarDefaults.exitUntilCollapsedScrollBehavior(rememberTopAppBarState())

    // Files leave and enter through the system file picker; the app needs no storage permission.
    val stamp = remember { java.time.LocalDate.now().format(java.time.format.DateTimeFormatter.BASIC_ISO_DATE) }
    val binary = "application/octet-stream"
    val backupTo = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument(binary)) { uri -> uri?.let(vm::backup) }
    var restoreUri by remember { mutableStateOf<Uri?>(null) }
    val restoreFrom = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            restoreUri = uri
            dialog = SettingsDialog.RESTORE_PASSWORD
        }
    }
    var importUri by remember { mutableStateOf<Uri?>(null) }
    val importFrom = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            importUri = uri
            dialog = SettingsDialog.IMPORT
        }
    }
    val exportTo = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument(binary)) { uri -> vm.finishExport(uri) }
    val mergeFrom = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> uri?.let(vm::merge) }
    val syncPick = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> uri?.let { vm.startSync(it, fresh = false) } }
    val syncCreate = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument(binary)) { uri -> uri?.let { vm.startSync(it, fresh = true) } }
    val markdownTo = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri -> uri?.let(vm::exportMarkdown) }
    LaunchedEffect(ui.exportReady) { if (ui.exportReady) exportTo.launch("notes-$stamp.bin") }

    Scaffold(
        modifier = Modifier.nestedScroll(scroll.nestedScrollConnection),
        snackbarHost = { SnackbarHost(snackbar) },
        topBar = {
            LargeTopAppBar(
                title = { Text(stringResource(R.string.settings)) },
                navigationIcon = {
                    IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(R.string.back)) }
                },
                scrollBehavior = scroll,
            )
        },
    ) { padding ->
        Column(
            Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState()).padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (ui.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            GroupTitle(R.string.theme_title)
            Group {
                Box(Modifier.padding(16.dp)) {
                    SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                        val modes = listOf(
                            AppSettings.ThemeMode.SYSTEM to R.string.theme_system,
                            AppSettings.ThemeMode.LIGHT to R.string.theme_light,
                            AppSettings.ThemeMode.DARK to R.string.theme_dark,
                        )
                        modes.forEachIndexed { i, (mode, label) ->
                            SegmentedButton(
                                selected = values.theme == mode,
                                onClick = { change(values.copy(theme = mode)) },
                                shape = SegmentedButtonDefaults.itemShape(i, modes.size),
                            ) { Text(stringResource(label), maxLines = 1) }
                        }
                    }
                }
                ValueRow(PaletteIcon, R.string.theme_own, stringResource(if (theme.css.isNotBlank()) R.string.bio_on else R.string.sync_off)) { themePage = true }
            }

            if (withVault) {
                GroupTitle(R.string.lock_title)
                Group {
                    SwitchRow(Icons.Filled.Lock, R.string.lock_on_screen_off, null, values.lockOnScreenOff) {
                        change(values.copy(lockOnScreenOff = it))
                    }
                    ValueRow(null, R.string.lock_idle, idleLabel(values.idleLockMinutes)) { dialog = SettingsDialog.IDLE }
                    ValueRow(null, R.string.lock_background, backgroundLabel(values.backgroundLockSeconds)) {
                        dialog = SettingsDialog.BACKGROUND
                    }
                    SwitchRow(null, R.string.lock_shake, R.string.lock_shake_hint, values.shakeLock) {
                        change(values.copy(shakeLock = it))
                    }
                    SwitchRow(null, R.string.lock_volume, R.string.lock_volume_hint, values.volumeLock) {
                        change(values.copy(volumeLock = it))
                    }
                }

                GroupTitle(R.string.editor_title)
                Group {
                    SwitchRow(CodeIcon, R.string.hide_markdown, R.string.hide_markdown_hint, values.hideMarkdown) {
                        change(values.copy(hideMarkdown = it))
                    }
                    SwitchRow(SwipeIcon, R.string.swipe_sections, R.string.swipe_sections_hint, values.swipeSections) {
                        change(values.copy(swipeSections = it))
                    }
                }

                GroupTitle(R.string.privacy_title)
                Group {
                    SwitchRow(ScreenshotIcon, R.string.allow_screenshots, R.string.allow_screenshots_hint, values.allowScreenshots) {
                        change(values.copy(allowScreenshots = it))
                    }
                    SwitchRow(null, R.string.incognito_keyboard, R.string.incognito_keyboard_hint, values.incognitoKeyboard) {
                        if (it) change(values.copy(incognitoKeyboard = true)) else dialog = SettingsDialog.INCOGNITO_OFF
                    }
                }

                GroupTitle(R.string.clipboard_title)
                Group {
                    SwitchRow(Icons.Filled.Edit, R.string.clipboard_clear, R.string.clipboard_clear_hint, values.clearClipboard) {
                        change(values.copy(clearClipboard = it))
                    }
                    SwitchRow(null, R.string.clipboard_block, R.string.clipboard_hint, values.blockCopy) {
                        change(values.copy(blockCopy = it))
                    }
                }
            }

            GroupTitle(R.string.transfer_title)
            Group {
                if (withVault) ActionRow(UploadIcon, R.string.backup_all, R.string.backup_all_hint) { backupTo.launch("backup-$stamp.bin") }
                ActionRow(DownloadIcon, R.string.import_vault, R.string.import_vault_hint) { importFrom.launch(arrayOf("*/*")) }
                ActionRow(RestoreIcon, R.string.restore_all, R.string.restore_all_hint) { dialog = SettingsDialog.RESTORE }
                if (withVault) {
                    ActionRow(Icons.Filled.AddCircle, R.string.merge_all, R.string.merge_all_hint) { dialog = SettingsDialog.MERGE }
                    ValueRow(Icons.Filled.Share, R.string.sync_title, ui.syncName ?: stringResource(R.string.sync_off)) { dialog = SettingsDialog.SYNC }
                }
            }
            if (!withVault) {
                Text(
                    stringResource(R.string.settings_locked),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                )
            }

            if (withVault) {
                Spacer(Modifier.height(12.dp))
                GroupTitle(R.string.vault_settings)
                Group {
                    ActionRow(Icons.Filled.Person, R.string.change_password, null) { dialog = SettingsDialog.CHANGE_PASSWORD }
                    if (canBiometrics || biometrics) {
                        ValueRow(KeyIcon, R.string.bio_title, stringResource(if (biometrics) R.string.bio_on else R.string.sync_off)) {
                            dialog = SettingsDialog.BIOMETRICS
                        }
                    }
                    ActionRow(UploadIcon, R.string.export_vault, R.string.export_vault_hint) { dialog = SettingsDialog.EXPORT }

                    ActionRow(Icons.Filled.Create, R.string.md_export, R.string.md_export_hint) { dialog = SettingsDialog.MD_EXPORT }
                    SwitchRow(Icons.Filled.Refresh, R.string.purge_manual, R.string.purge_hint_short, ui.purgeManual, vm::setPurgeManual)
                    if (ui.purgeManual) {
                        ValueRow(null, R.string.purge_now, stringResource(R.string.kb, ui.pendingPurgeBlocks * 4)) {
                            if (ui.pendingPurgeBlocks > 0) vm.purgeNow()
                        }
                    }
                    ActionRow(
                        Icons.Filled.Warning, R.string.wipe_title,
                        if (ui.wipeArmed) R.string.wipe_is_armed else R.string.wipe_row_hint,
                    ) { dialog = SettingsDialog.WIPE }
                    ValueRow(Icons.Filled.Build, R.string.reclaim_title, stringResource(R.string.kb, ui.reclaimableBlocks * 4)) {
                        if (ui.reclaimableBlocks > 0) dialog = SettingsDialog.RECLAIM
                    }
                    ActionRow(Icons.Filled.Delete, R.string.delete_vault, R.string.delete_vault_hint, danger = true) {
                        dialog = SettingsDialog.DELETE_VAULT
                    }
                }
            }

            // The app has no internet access: a link opens in the browser.
            GroupTitle(R.string.support_title)
            Group {
                val open = { url: String ->
                    runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
                    Unit
                }
                ActionRow(Icons.Filled.Star, R.string.support_star, R.string.support_star_hint) { open(REPO_URL) }
                ActionRow(Icons.Filled.Info, R.string.support_issues, R.string.support_issues_hint) { open("$REPO_URL/issues") }
                if (crash != null) {
                    ActionRow(Icons.Filled.Warning, R.string.crash_report, R.string.crash_report_hint) { dialog = SettingsDialog.CRASH }
                }
            }
            Spacer(Modifier.height(32.dp))
        }
    }

    val close = { dialog = null }
    if (dialog == SettingsDialog.INCOGNITO_OFF) {
        AlertDialog(
            onDismissRequest = close,
            icon = { Icon(Icons.Filled.Warning, null) },
            title = { Text(stringResource(R.string.incognito_off_title)) },
            text = { Text(stringResource(R.string.incognito_off_text)) },
            confirmButton = {
                TextButton(onClick = { change(values.copy(incognitoKeyboard = false)); close() }) {
                    Text(stringResource(R.string.turn_off), color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = { TextButton(onClick = close) { Text(stringResource(R.string.cancel)) } },
        )
    }
    if (dialog == SettingsDialog.BIOMETRICS) {
        BiometricsDialog(
            on = biometrics,
            onEnable = { close(); vm.enableBiometrics(context) },
            onDisable = { close(); vm.disableBiometrics() },
            onDismiss = close,
        )
    }
    if (dialog == SettingsDialog.CRASH) {
        CrashDialog(
            crash.orEmpty(),
            onCopy = { (context.applicationContext as app.palimpsest.PalimpsestApp).clipboard.copy(crash.orEmpty()) },
            onDelete = { app.palimpsest.CrashLog.delete(context); crash = null; close() },
            onDismiss = close,
        )
    }
    if (ui.joinSync) {
        AlertDialog(
            onDismissRequest = vm::dismissJoinSync,
            icon = { Icon(Icons.Filled.Share, null) },
            title = { Text(stringResource(R.string.sync_join_title)) },
            text = { Text(stringResource(R.string.sync_join_text), style = MaterialTheme.typography.bodyMedium) },
            confirmButton = {
                TextButton(onClick = {
                    vm.dismissJoinSync()
                    restoreUri = values.syncUri?.let(Uri::parse)
                    if (restoreUri != null) dialog = SettingsDialog.RESTORE_PASSWORD
                }) { Text(stringResource(R.string.sync_join_button), color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = vm::dismissJoinSync) { Text(stringResource(R.string.cancel)) } },
        )
    }
    ui.largeMerge?.let { large ->
        AlertDialog(
            onDismissRequest = vm::dismissLargeMerge,
            icon = { Icon(Icons.Filled.Warning, null) },
            text = { Text(stringResource(R.string.merge_large, (large.blocks.toLong() * 4096 / (1024 * 1024)).coerceAtLeast(1)), style = MaterialTheme.typography.bodyLarge) },
            confirmButton = { TextButton(onClick = vm::confirmLargeMerge) { Text(stringResource(R.string.merge_large_button)) } },
            dismissButton = { TextButton(onClick = vm::dismissLargeMerge) { Text(stringResource(R.string.cancel)) } },
        )
    }
    when (dialog) {
        SettingsDialog.IDLE -> ChoiceDialog(
            R.string.lock_idle, AppSettings.IDLE_OPTIONS.map { it to idleLabel(it) }, values.idleLockMinutes,
            onPick = { change(values.copy(idleLockMinutes = it)); close() }, onDismiss = close,
        )
        SettingsDialog.BACKGROUND -> ChoiceDialog(
            R.string.lock_background, AppSettings.BACKGROUND_OPTIONS.map { it to backgroundLabel(it) }, values.backgroundLockSeconds,
            onPick = { change(values.copy(backgroundLockSeconds = it)); close() }, onDismiss = close,
        )
        SettingsDialog.CHANGE_PASSWORD -> ChangePasswordDialog(
            onSubmit = { o, ok, n, r, nk -> vm.changePassword(o, ok, n, r, nk); close() },
            onDismiss = close,
        )
        SettingsDialog.WIPE -> WipeDialog(ui.wipeArmed, onArm = { pw, k -> vm.armWipe(pw, k); close() }, onDisarm = { vm.disarmWipe(); close() }, onDismiss = close)
        SettingsDialog.RECLAIM -> ConfirmDialog(R.string.reclaim_confirm, R.string.reclaim_button, danger = false, onConfirm = { vm.reclaimSpace(); close() }, onDismiss = close)
        SettingsDialog.DELETE_VAULT -> ConfirmDialog(R.string.delete_vault_confirm, R.string.delete, danger = true, onConfirm = { vm.deleteVault(); close() }, onDismiss = close)
        SettingsDialog.RESTORE -> ConfirmDialog(R.string.restore_confirm, R.string.restore_button, danger = true, onConfirm = {
            close()
            restoreFrom.launch(arrayOf("*/*"))
        }, onDismiss = close)
        // Replacing cannot be undone: only a backup the password opens is taken.
        SettingsDialog.RESTORE_PASSWORD -> ImportDialog(
            title = R.string.restore_password_title, hint = R.string.restore_password_hint, button = R.string.restore_button, icon = RestoreIcon,
            onSubmit = { pw, k ->
                restoreUri?.let { vm.restore(it, pw, k) }
                restoreUri = null
                close()
            },
            onDismiss = { restoreUri = null; close() },
        )
        SettingsDialog.IMPORT -> ImportDialog(onSubmit = { pw, k ->
            importUri?.let { vm.importVault(it, pw, k) }
            importUri = null
            close()
        }, onDismiss = { importUri = null; close() })
        SettingsDialog.EXPORT -> ExportDialog(onSubmit = { p, r -> vm.prepareExport(p, r); close() }, onDismiss = close)
        SettingsDialog.MERGE -> ConfirmDialog(R.string.merge_confirm, R.string.merge_button, danger = false, onConfirm = {
            close()
            mergeFrom.launch(arrayOf("*/*"))
        }, onDismiss = close)
        SettingsDialog.SYNC -> SyncDialog(
            current = ui.syncName,
            onPick = { close(); syncPick.launch(arrayOf("*/*")) },
            // A neutral name, unique to the minute: the file sits in someone else's cloud (R11c).
            onCreate = { close(); syncCreate.launch("sync-${java.time.LocalDateTime.now().format(java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd-HHmm"))}.bin") },
            onSyncNow = { close(); vm.syncNow() },
            onStop = { close(); vm.stopSync() },
            onDismiss = close,
        )
        SettingsDialog.MD_EXPORT -> ConfirmDialog(R.string.md_export_confirm, R.string.md_export_button, danger = true, onConfirm = {
            close()
            markdownTo.launch("notes-$stamp.zip")
        }, onDismiss = close)
        SettingsDialog.CRASH, SettingsDialog.INCOGNITO_OFF, SettingsDialog.BIOMETRICS, null -> Unit
    }
}

@Composable
private fun idleLabel(minutes: Int) = if (minutes == 0) stringResource(R.string.never) else stringResource(R.string.minutes, minutes)

@Composable
private fun backgroundLabel(seconds: Int) = when {
    seconds == AppSettings.NEVER -> stringResource(R.string.never)
    seconds == 0 -> stringResource(R.string.immediately)
    seconds >= 3600 -> stringResource(R.string.hours, seconds / 3600)
    else -> stringResource(R.string.minutes, seconds / 60)
}

@Composable
private fun GroupTitle(@StringRes text: Int) {
    Text(
        stringResource(text),
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(start = 16.dp, top = 12.dp, bottom = 2.dp),
    )
}

@Composable
private fun Group(content: @Composable ColumnScope.() -> Unit) {
    Surface(shape = rounded(24.dp), color = MaterialTheme.colorScheme.surfaceContainerLow, modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(vertical = 4.dp), content = content)
    }
}

private val rowColors @Composable get() = ListItemDefaults.colors(containerColor = Color.Transparent)

@Composable
private fun RowIcon(icon: ImageVector?, danger: Boolean = false) {
    if (icon != null) {
        Icon(icon, null, tint = if (danger) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
    } else {
        Spacer(Modifier.size(24.dp))
    }
}

@Composable
private fun SwitchRow(icon: ImageVector?, @StringRes title: Int, @StringRes hint: Int?, checked: Boolean, onChange: (Boolean) -> Unit) {
    ListItem(
        headlineContent = { Text(stringResource(title)) },
        supportingContent = hint?.let { { Text(stringResource(it)) } },
        leadingContent = { RowIcon(icon) },
        trailingContent = { Switch(checked = checked, onCheckedChange = onChange) },
        colors = rowColors,
        modifier = Modifier.clickableRow { onChange(!checked) },
    )
}

@Composable
private fun ValueRow(icon: ImageVector?, @StringRes title: Int, value: String, onClick: () -> Unit) {
    ListItem(
        headlineContent = { Text(stringResource(title)) },
        leadingContent = { RowIcon(icon) },
        trailingContent = { Text(value, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.primary) },
        colors = rowColors,
        modifier = Modifier.clickableRow(onClick),
    )
}

@Composable
private fun ActionRow(icon: ImageVector?, @StringRes title: Int, @StringRes hint: Int?, danger: Boolean = false, onClick: () -> Unit) {
    val color = if (danger) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface
    ListItem(
        headlineContent = { Text(stringResource(title), color = color) },
        supportingContent = hint?.let { { Text(stringResource(it)) } },
        leadingContent = { RowIcon(icon, danger) },
        colors = rowColors,
        modifier = Modifier.clickableRow(onClick),
    )
}

private fun Modifier.clickableRow(onClick: () -> Unit) = clickable(onClick = onClick)

// ---- Dialogs ---------------------------------------------------------------------------------

@Composable
private fun <T> ChoiceDialog(@StringRes title: Int, options: List<Pair<T, String>>, current: T, onPick: (T) -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(title)) },
        text = {
            Column {
                for ((value, label) in options) {
                    Row(
                        Modifier.fillMaxWidth().clickableRow { onPick(value) }.padding(vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        RadioButton(selected = value == current, onClick = { onPick(value) })
                        Text(label, style = MaterialTheme.typography.bodyLarge)
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } },
    )
}

@Composable
private fun ConfirmDialog(@StringRes text: Int, @StringRes confirm: Int, danger: Boolean, onConfirm: () -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        text = { Text(stringResource(text), style = MaterialTheme.typography.bodyLarge) },
        confirmButton = {
            TextButton(onClick = onConfirm) {
                Text(stringResource(confirm), color = if (danger) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary)
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } },
    )
}

/**
 * A fingerprint or a face for this vault. When it is on, nothing here says for which vault:
 * the app does not know, and whoever opened this one must not learn that there is another.
 */
@Composable
private fun BiometricsDialog(on: Boolean, onEnable: () -> Unit, onDisable: () -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        icon = { Icon(KeyIcon, null) },
        title = { Text(stringResource(R.string.bio_title)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                if (on) Text(stringResource(R.string.bio_is_on), style = MaterialTheme.typography.bodyMedium)
                Text(stringResource(R.string.bio_warning), style = MaterialTheme.typography.bodyMedium)
            }
        },
        confirmButton = { TextButton(onClick = onEnable) { Text(stringResource(R.string.bio_enable)) } },
        dismissButton = {
            if (on) TextButton(onClick = onDisable) { Text(stringResource(R.string.turn_off), color = MaterialTheme.colorScheme.error) }
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) }
        },
    )
}

/**
 * Sync with a document in a cloud drive or a synced folder. Off: what it does, the risk, and
 * the two ways in. On: sync now or stop.
 */
@Composable
private fun SyncDialog(
    current: String?,
    onPick: () -> Unit,
    onCreate: () -> Unit,
    onSyncNow: () -> Unit,
    onStop: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        icon = { Icon(Icons.Filled.Share, null) },
        title = { Text(stringResource(R.string.sync_title)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                if (current != null) Text(current, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary)
                Text(stringResource(R.string.sync_explain), style = MaterialTheme.typography.bodyMedium)
                Text(stringResource(R.string.sync_warning), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                if (current == null) {
                    TextButton(onClick = onCreate) { Text(stringResource(R.string.sync_create)) }
                    TextButton(onClick = onPick) { Text(stringResource(R.string.sync_pick)) }
                }
            }
        },
        confirmButton = {
            if (current != null) TextButton(onClick = onSyncNow) { Text(stringResource(R.string.sync_now)) }
        },
        dismissButton = {
            if (current != null) {
                TextButton(onClick = onStop) { Text(stringResource(R.string.sync_stop), color = MaterialTheme.colorScheme.error) }
            } else {
                TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) }
            }
        },
    )
}

@Composable
private fun ChangePasswordDialog(onSubmit: (String, ByteArray?, String, String, ByteArray?) -> Unit, onDismiss: () -> Unit) {
    var old by remember { mutableStateOf("") }
    var oldKey by remember { mutableStateOf<Keyfile?>(null) }
    var new by remember { mutableStateOf("") }
    var repeat by remember { mutableStateOf("") }
    var newKey by remember { mutableStateOf<Keyfile?>(null) }
    var readingOld by remember { mutableStateOf(false) }
    var readingNew by remember { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.change_password)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                PasswordBox(old, { old = it }, R.string.current_password)
                KeyfileRow(oldKey, { oldKey = it }, onBusy = { readingOld = it })
                PasswordBox(new, { new = it }, R.string.new_password)
                PasswordStrengthMeter(new)
                PasswordBox(repeat, { repeat = it }, R.string.repeat_password)
                KeyfileRow(newKey, { newKey = it }, canCreate = true, onBusy = { readingNew = it })
                Text(stringResource(R.string.keyfile_change_note), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text(stringResource(R.string.password_change_note), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        },
        confirmButton = {
            TextButton(onClick = { onSubmit(old, oldKey?.digest, new, repeat, newKey?.digest) }, enabled = old.isNotEmpty() && new.isNotEmpty() && !readingOld && !readingNew) {
                Text(stringResource(R.string.change_password))
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } },
    )
}

@Composable
private fun ImportDialog(
    onSubmit: (String, ByteArray?) -> Unit,
    onDismiss: () -> Unit,
    @StringRes title: Int = R.string.import_password_title,
    @StringRes hint: Int = R.string.import_password_hint,
    @StringRes button: Int = R.string.import_button,
    icon: ImageVector = DownloadIcon,
) {
    var password by remember { mutableStateOf("") }
    var keyfile by remember { mutableStateOf<Keyfile?>(null) }
    var reading by remember { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = onDismiss,
        icon = { Icon(icon, null) },
        title = { Text(stringResource(title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                PasswordBox(password, { password = it }, R.string.password)
                KeyfileRow(keyfile, { keyfile = it }, onBusy = { reading = it })
                Text(stringResource(hint), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        },
        confirmButton = {
            TextButton(onClick = { onSubmit(password, keyfile?.digest) }, enabled = password.isNotEmpty() && !reading) { Text(stringResource(button)) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } },
    )
}

@Composable
private fun ExportDialog(onSubmit: (String, String) -> Unit, onDismiss: () -> Unit) {
    var password by remember { mutableStateOf("") }
    var repeat by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        icon = { Icon(UploadIcon, null) },
        title = { Text(stringResource(R.string.export_vault)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                PasswordBox(password, { password = it }, R.string.password)
                PasswordStrengthMeter(password)
                PasswordBox(repeat, { repeat = it }, R.string.repeat_password)
                Text(stringResource(R.string.export_password_note), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        },
        confirmButton = {
            TextButton(onClick = { onSubmit(password, repeat) }, enabled = password.isNotEmpty()) { Text(stringResource(R.string.export_button)) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } },
    )
}

@Composable
private fun WipeDialog(armed: Boolean, onArm: (String, ByteArray?) -> Unit, onDisarm: () -> Unit, onDismiss: () -> Unit) {
    var target by remember { mutableStateOf("") }
    var keyfile by remember { mutableStateOf<Keyfile?>(null) }
    var reading by remember { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = onDismiss,
        icon = { Icon(Icons.Filled.Warning, null) },
        title = { Text(stringResource(R.string.wipe_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(stringResource(R.string.wipe_hint), style = MaterialTheme.typography.bodyMedium)
                if (armed) {
                    Text(stringResource(R.string.wipe_is_armed), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.titleSmall)
                } else {
                    PasswordBox(target, { target = it }, R.string.wipe_target_password)
                    KeyfileRow(keyfile, { keyfile = it }, onBusy = { reading = it })
                }
            }
        },
        confirmButton = {
            if (armed) {
                TextButton(onClick = onDisarm) { Text(stringResource(R.string.wipe_disarm)) }
            } else {
                TextButton(onClick = { onArm(target, keyfile?.digest) }, enabled = target.isNotEmpty() && !reading) {
                    Text(stringResource(R.string.wipe_arm), color = MaterialTheme.colorScheme.error)
                }
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } },
    )
}

/** The last crash report, to paste into an issue. */
@Composable
private fun CrashDialog(report: String, onCopy: () -> Unit, onDelete: () -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        icon = { Icon(Icons.Filled.Warning, null) },
        title = { Text(stringResource(R.string.crash_report)) },
        text = {
            Column {
                Text(stringResource(R.string.crash_report_explain), style = MaterialTheme.typography.bodyMedium)
                Spacer(Modifier.height(12.dp))
                Surface(shape = rounded(12.dp), color = MaterialTheme.colorScheme.surfaceContainerHigh) {
                    Text(
                        report,
                        style = MaterialTheme.typography.bodySmall.copy(fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace),
                        modifier = Modifier
                            .heightIn(max = 320.dp)
                            .verticalScroll(rememberScrollState())
                            .horizontalScroll(rememberScrollState())
                            .padding(12.dp),
                        softWrap = false,
                    )
                }
            }
        },
        confirmButton = { TextButton(onClick = onCopy) { Text(stringResource(R.string.copy)) } },
        dismissButton = { TextButton(onClick = onDelete) { Text(stringResource(R.string.delete)) } },
    )
}

package app.palimpsest.ui

import androidx.compose.runtime.mutableStateMapOf
import android.graphics.Typeface
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import kotlinx.coroutines.launch
import androidx.compose.material3.DatePicker
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.rememberDatePickerState
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.material.icons.filled.Close
import androidx.compose.ui.text.AnnotatedString
import android.view.inputmethod.InputMethodManager
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.RowScope
import androidx.compose.material.icons.filled.Check
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.withFrameNanos
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.draw.clip
import app.palimpsest.ffi.AttachmentInfo
import androidx.core.content.ContextCompat
import androidx.compose.material3.LinearProgressIndicator
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.compose.rememberLauncherForActivityResult
import android.content.pm.PackageManager
import android.content.Context
import android.Manifest
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.material.icons.filled.Edit
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.interaction.MutableInteractionSource
import android.net.Uri
import android.content.Intent
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.staggeredgrid.LazyVerticalStaggeredGrid
import androidx.compose.foundation.lazy.staggeredgrid.StaggeredGridCells
import androidx.compose.foundation.lazy.staggeredgrid.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Clear
import androidx.compose.material.icons.filled.DateRange
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.LocalContentColor
import androidx.compose.runtime.DisposableEffect
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.palimpsest.R
import app.palimpsest.ffi.EntryKind
import app.palimpsest.ffi.EntrySummary
import app.palimpsest.ffi.Folder
import app.palimpsest.ui.ThemeCss.Part
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.Locale

// ---- Editor -------------------------------------------------------------------------------

@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
fun EditorScreen(draft: Draft, ui: UiState, vm: AppViewModel) {
    val folders = ui.folders
    var dialog by remember { mutableStateOf<String?>(null) } // "color" | "folder" | "attach"
    var pendingLink by remember { mutableStateOf<String?>(null) }
    var linksOpen by remember { mutableStateOf(false) }
    var camera by remember { mutableStateOf(false) }
    var recording by remember { mutableStateOf(false) }
    var viewing by remember { mutableStateOf<String?>(null) }
    var removing by remember { mutableStateOf<AttachmentInfo?>(null) }
    val cameraPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { if (it) camera = true }
    val micPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { if (it) recording = true }
    val gallery = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri -> uri?.let(vm::attachFromGallery) }
    val videoPick = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri -> uri?.let(vm::attachVideo) }
    val filePick = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> uri?.let(vm::attachFile) }
    var video by remember { mutableStateOf<AttachmentInfo?>(null) }
    var file by remember { mutableStateOf<AttachmentInfo?>(null) }
    // A photo or a video about to be saved as a plain file: asks first.
    var copying by remember { mutableStateOf<AttachmentInfo?>(null) }
    val saveTo = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("*/*"), vm::saveAttachment)
    // Existing entries open for reading; new or empty ones straight into editing. A read-only
    // entry (or one that burnt as it opened) stays in reading until the flag is taken off.
    val locked = draft.readOnly || draft.burnt
    var editing by remember { mutableStateOf((draft.entryId == null || draft.body.isBlank()) && !locked) }
    LaunchedEffect(locked) { if (locked) editing = false }
    val context = LocalContext.current
    // The colour marks the card in the list; inside, the entry keeps the plain background.
    val tint = noteColor(draft.color)
    val background = MaterialTheme.colorScheme.surface
    val title = look[Part.TITLE]
    val isNote = draft.kind == EntryKind.NOTE

    // The body as blocks. Our own edits come back through the view model; anything else
    // (an attachment removed, a conflict merged) rebuilds the blocks.
    // Compared with the body the blocks were last built from (not with their serialization,
    // which may tidy old bodies) and with bodies we sent that may still be on their way.
    var doc by remember { mutableStateOf(Doc.parse(draft.body)) }
    var source by remember { mutableStateOf(draft.body) }
    val sent = remember { ArrayDeque<String>() }
    if (draft.body != source && draft.body !in sent) {
        doc = Doc.parse(draft.body)
        source = draft.body
        sent.clear()
    }
    fun commit(next: List<DocBlock>) {
        doc = next
        val body = Doc.serialize(next)
        source = body
        sent.addLast(body)
        if (sent.size > 64) sent.removeFirst()
        vm.editBody(body)
    }

    // One history for the whole entry: typing in any field and changes to the layout.
    val undoLog = remember { mutableStateListOf<EditStep>() }
    val redoLog = remember { mutableStateListOf<EditStep>() }
    val controllers = remember { HashMap<Long, MdController>() }
    fun controllerFor(key: Long) = controllers.getOrPut(key) {
        MdController().also { c ->
            c.onSnapshot = {
                undoLog.add(EditStep.Typing(c))
                if (undoLog.size > 300) undoLog.removeAt(0)
                redoLog.clear()
            }
        }
    }
    fun commitLayout(next: List<DocBlock>) {
        undoLog.add(EditStep.Layout(doc))
        redoLog.clear()
        commit(next)
    }
    fun undo() {
        while (undoLog.isNotEmpty()) {
            when (val s = undoLog.removeAt(undoLog.lastIndex)) {
                is EditStep.Typing -> if (s.field.undo()) {
                    redoLog.add(s)
                    return
                }
                is EditStep.Layout -> {
                    redoLog.add(EditStep.Layout(doc))
                    commit(s.doc)
                    return
                }
            }
        }
    }
    fun redo() {
        while (redoLog.isNotEmpty()) {
            when (val s = redoLog.removeAt(redoLog.lastIndex)) {
                is EditStep.Typing -> if (s.field.redo()) {
                    undoLog.add(s)
                    return
                }
                is EditStep.Layout -> {
                    undoLog.add(EditStep.Layout(doc))
                    commit(s.doc)
                    return
                }
            }
        }
    }
    var active by remember { mutableStateOf<MdController?>(null) }
    // Toggles opened in this visit (by block key): opening one is not an edit, so not stored.
    val openToggles = remember { mutableStateMapOf<Long, Boolean>() }
    var insertOpen by remember { mutableStateOf(false) }
    var selected by remember { mutableStateOf<Long?>(null) }
    var focus by remember { mutableStateOf<FocusRequest?>(null) }
    val drag = remember { PhotoDrag() }
    val scroll = rememberScrollState()
    val embedded = remember(doc) { Doc.embeddedIds(doc) }
    val loose = draft.attachments.filter { it.attachmentId !in embedded }
    val selectedPhoto = doc.firstOrNull { it.key == selected } as? DocPhoto
    if (selected != null && selectedPhoto == null) selected = null
    val words = remember(draft.title, doc) {
        Md.wordCount(
            draft.title + " " + doc.joinToString(" ") {
                when (it) {
                    is DocText -> it.text
                    is DocPhoto -> it.side
                    is DocTable -> it.cells.flatten().joinToString(" ")
                    is DocToggle -> it.summary + " " + it.body
                }
            },
        )
    }

    // Tables: the cell with focus (its tools replace the text tools) and a cell to move focus to.
    var cell by remember { mutableStateOf<TableCell?>(null) }
    var cellFocus by remember { mutableStateOf<TableCell?>(null) }
    val focusedCell = cell
    val focusedTable = focusedCell?.let { c -> doc.firstOrNull { it.key == c.key } as? DocTable }
    if (focusedCell != null && focusedTable == null) cell = null
    // Typing in one cell is one undo step until another cell is edited or two seconds pass.
    val lastCellEdit = remember { arrayOfNulls<Pair<TableCell, Long>>(1) }
    fun editCell(c: TableCell, text: String) {
        val t = doc.firstOrNull { it.key == c.key } as? DocTable ?: return
        if (t.cells.getOrNull(c.row)?.getOrNull(c.col)?.let { it == text } != false) return
        val now = android.os.SystemClock.uptimeMillis()
        val last = lastCellEdit[0]
        val next = Doc.updateTable(doc, c.key) { it.setCell(c.row, c.col, text) }
        if (last != null && last.first == c && now - last.second < 2000) commit(next) else commitLayout(next)
        lastCellEdit[0] = c to now
    }
    fun changeTable(t: DocTable, focusTo: TableCell) {
        commitLayout(Doc.updateTable(doc, t.key) { t })
        lastCellEdit[0] = null
        cell = focusTo
        cellFocus = focusTo
    }
    fun nextCell(c: TableCell) {
        val t = doc.firstOrNull { it.key == c.key } as? DocTable ?: return
        cellFocus = when {
            c.col + 1 < t.cols -> c.copy(col = c.col + 1)
            c.row + 1 < t.rows -> TableCell(c.key, c.row + 1, 0)
            else -> {
                // Past the last cell: a new row, as in a spreadsheet.
                commitLayout(Doc.updateTable(doc, c.key) { it.addRow(it.rows) })
                TableCell(c.key, t.rows, 0)
            }
        }
    }
    val rootView = LocalView.current
    /** Puts the keyboard away, whichever field has it. */
    fun hideKeyboard() {
        rootView.findFocus()?.clearFocus()
        rootView.context.getSystemService(InputMethodManager::class.java)?.hideSoftInputFromWindow(rootView.windowToken, 0)
    }
    // Left open, it would stay over the list after the entry closes or over the reader.
    DisposableEffect(Unit) { onDispose { hideKeyboard() } }
    LaunchedEffect(editing) { if (!editing) hideKeyboard() }
    fun leaveCell() {
        rootView.findFocus()?.let { v ->
            v.clearFocus()
            v.context.getSystemService(InputMethodManager::class.java)?.hideSoftInputFromWindow(v.windowToken, 0)
        }
        cell = null
    }
    /**
     * Puts a new block where the cursor is: in place of an empty line, or under the cursor's
     * line; with [takeLine] the line's text goes into the block ([make] gets it) and the line
     * goes. In a field beside a photo or inside a toggle, the block goes after that one; with
     * no cursor, at the end.
     */
    fun insertBlock(takeLine: Boolean, make: (String) -> DocBlock): DocBlock {
        val c = active
        val key = controllers.entries.firstOrNull { it.value === c }?.key
        val view = c?.view
        val text = view?.text?.toString()
        val here = key?.let { k -> doc.firstOrNull { it.key == k } as? DocText }
        lateinit var made: DocBlock
        val next = if (here != null && view != null && text != null) {
            val cur = view.selectionEnd.coerceIn(0, text.length)
            var ls = cur
            while (ls > 0 && text[ls - 1] != '\n') ls--
            val le = text.indexOf('\n', cur).let { if (it < 0) text.length else it }
            val line = text.substring(ls, le)
            if (line.isBlank() || takeLine) {
                made = make(if (takeLine) line else "")
                val cut = text.removeRange(ls, minOf(le + 1, text.length))
                Doc.insert(Doc.setText(doc, here.key, cut), made, here.key, ls)
            } else {
                made = make("")
                Doc.insert(doc, made, here.key, le)
            }
        } else {
            made = make("")
            val parent = key?.let { k -> doc.indexOfFirst { it.key == kotlin.math.abs(k) } } ?: -1
            if (parent >= 0) {
                doc.getOrNull(parent + 1)?.let { Doc.insert(doc, made, it.key, 0) } ?: doc
            } else {
                (doc.last() as DocText).let { Doc.insert(doc, made, it.key, it.text.length) }
            }
        }
        commitLayout(next)
        return made
    }

    /** A new table under the cursor's line, or at the end; focus goes to its first cell. */
    fun insertTable() {
        val t = insertBlock(takeLine = false) { DocTable.empty(Doc.key()) }
        cellFocus = TableCell(t.key, 0, 0)
    }

    /** A new toggle, open; the cursor's line (if it has text) becomes its summary. */
    fun insertToggle() {
        val k = Doc.key()
        openToggles[k] = true
        val t = insertBlock(takeLine = true) { line ->
            val summary = line.trim().replaceFirst(Regex("""^([-*+]\s+\[[ xX]]\s?|[-*+]\s+|\d{1,9}[.)]\s+|>\s?|#{1,6}\s+)"""), "")
            DocToggle(k, summary, "")
        } as DocToggle
        focus = FocusRequest(k, t.summary.length)
    }

    /** Enter in a toggle's summary goes into its body, as in Notion: what follows the cursor goes there too. */
    fun editToggleSummary(key: Long, text: String) {
        val cut = text.indexOf('\n')
        if (cut < 0) return commit(Doc.updateToggle(doc, key) { it.copy(summary = text) })
        val rest = text.substring(cut + 1).replace("\n", " ")
        commit(Doc.updateToggle(doc, key) { t -> t.copy(summary = text.substring(0, cut), body = if (t.body.isEmpty()) rest else join(rest, t.body)) })
        openToggles[key] = true
        focus = FocusRequest(-key, 0)
    }

    fun select(key: Long?) {
        selected = key
        if (key != null) {
            cell = null
            // The photo takes over: the keyboard goes away and the bar shows the photo's options.
            active?.view?.let { v ->
                v.clearFocus()
                v.context.getSystemService(InputMethodManager::class.java)?.hideSoftInputFromWindow(v.windowToken, 0)
            }
        }
    }

    drag.doc = doc
    drag.allowText = editing
    drag.onDrop = { item, target ->
        when (target) {
            is DropTarget.Text -> {
                val photo = item.docKey ?: Doc.key()
                commitLayout(
                    if (item.docKey != null) Doc.move(doc, item.docKey, target.key, target.offset)
                    else Doc.insert(doc, DocPhoto(photo, item.id, MdAlign.CENTER, MdSize.L), target.key, target.offset),
                )
                select(photo)
            }
            is DropTarget.Strip -> {
                val rest = if (item.docKey != null) Doc.remove(doc, item.docKey) else doc
                if (item.docKey != null) {
                    commitLayout(rest)
                    selected = null
                }
                val inText = Doc.embeddedIds(rest)
                val strip = draft.attachments.map { it.attachmentId }.filter { it !in inText && it != item.id }.toMutableList()
                strip.add(target.index.coerceIn(0, strip.size), item.id)
                val order = strip + draft.attachments.map { it.attachmentId }.filter { it in inText }
                if (order != draft.attachments.map { it.attachmentId }) vm.reorderAttachments(order)
            }
        }
    }
    // Near the top or bottom edge a held photo scrolls the page.
    val edge = with(LocalDensity.current) { 72.dp.toPx() }
    LaunchedEffect(drag.item != null) {
        while (drag.item != null) {
            withFrameNanos { }
            val v = drag.viewport
            val y = drag.pointer.y
            val dy = when {
                y < v.top + edge -> -(v.top + edge - y).coerceAtMost(edge) / 4
                y > v.bottom - edge -> (y - v.bottom + edge).coerceAtMost(edge) / 4
                else -> 0f
            }
            if (dy != 0f) scroll.scrollBy(dy)
            drag.refresh()
        }
    }
    BackHandler(enabled = selected != null) { selected = null }
    // Picking an entry to link to: the field to insert into, and whether "[[" was typed.
    var linking by remember { mutableStateOf<Pair<MdController, Boolean>?>(null) }
    val followLink: (String) -> Unit = { url ->
        when {
            url.startsWith("note:") -> vm.openLinked(url.removePrefix("note:"))
            url.startsWith("folder:") -> vm.openFolder(url.removePrefix("folder:"))
            else -> pendingLink = url
        }
    }

    // Search inside the entry; opened from a search in the list, it starts with that query.
    var finding by remember { mutableStateOf(Md.findTerms(ui.query).isNotEmpty()) }
    var findText by remember { mutableStateOf(ui.query.split(' ').filterNot { it.startsWith("#") }.joinToString(" ").trim()) }
    val find = if (finding) Md.findTerms(findText) else emptyList()
    val findHits = remember { FindHits() }
    var readTop by remember { mutableStateOf(0f) }
    val jumpMargin = with(LocalDensity.current) { 120.dp.toPx() }
    val scope = rememberCoroutineScope()
    /** Puts a match in view: in the editor the cursor selects it, in read mode the page scrolls. */
    fun jump(hit: FindHits.Hit) {
        val field = hit.field
        if (field != null) {
            field.requestFocus()
            field.setSelection(hit.start.coerceAtMost(field.length()), hit.end.coerceAtMost(field.length()))
        } else {
            scope.launch { scroll.animateScrollTo((scroll.value + hit.y - readTop - jumpMargin).toInt().coerceAtLeast(0)) }
        }
    }
    BackHandler(enabled = finding && selected == null) { finding = false }

    fun startCamera() {
        if (granted(context, Manifest.permission.CAMERA)) camera = true else cameraPermission.launch(Manifest.permission.CAMERA)
    }
    fun startVoice() {
        if (granted(context, Manifest.permission.RECORD_AUDIO)) recording = true else micPermission.launch(Manifest.permission.RECORD_AUDIO)
    }

    /** One choice from the insert menu: the "/" and its filter go first. */
    fun runInsert(item: InsertItem) {
        val c = active
        if (c?.slashQuery != null) c.takeSlash()
        insertOpen = false
        when (item) {
            InsertItem.H1 -> c?.setHeading(1)
            InsertItem.H2 -> c?.setHeading(2)
            InsertItem.H3 -> c?.setHeading(3)
            InsertItem.BULLETS -> c?.list(MdController.ListKind.BULLET)
            InsertItem.NUMBERS -> c?.list(MdController.ListKind.NUMBERED)
            InsertItem.TASKS -> c?.list(MdController.ListKind.TASK)
            InsertItem.QUOTE -> c?.list(MdController.ListKind.QUOTE)
            InsertItem.TOGGLE -> insertToggle()
            InsertItem.TABLE -> insertTable()
            InsertItem.CODE -> c?.insertFence("```", "```")
            InsertItem.FORMULA -> c?.insertFence("$$", "$$")
            InsertItem.DIVIDER -> c?.divider()
            InsertItem.NOTE_LINK -> c?.let { linking = it to false }
            InsertItem.WEB_LINK -> c?.link()
            InsertItem.DATE -> c?.insertText(LocalDate.now().format(DateTimeFormatter.ofLocalizedDate(FormatStyle.LONG)))
            InsertItem.PHOTO -> gallery.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
            InsertItem.CAMERA -> startCamera()
            InsertItem.VIDEO -> videoPick.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.VideoOnly))
            InsertItem.FILE -> filePick.launch(arrayOf("*/*"))
            InsertItem.VOICE -> startVoice()
        }
    }
    BackHandler(enabled = insertOpen) { insertOpen = false }

    // Toggles: open ones, and any holding a match of a search inside the entry.
    val found = remember(doc, find) {
        if (find.isEmpty()) emptySet()
        else doc.filterIsInstance<DocToggle>().filter { t -> find.any { t.summary.contains(it, true) || t.body.contains(it, true) } }.map { it.key }.toSet()
    }
    val toggles = ToggleState(
        isOpen = { k -> openToggles[k] == true || k in found },
        onToggle = { k -> openToggles[k] = !(openToggles[k] == true || k in found) },
        onSummary = ::editToggleSummary,
        onBody = { k, t -> commit(Doc.updateToggle(doc, k) { it.copy(body = t) }) },
        onUnwrap = { k ->
            val (next, f) = Doc.unwrap(doc, k)
            commitLayout(next)
            focus = f
        },
        summaryHint = stringResource(R.string.toggle_hint),
        bodyHint = stringResource(R.string.toggle_body_hint),
    )

    CompositionLocalProvider(LocalFindHits provides findHits) {
    Box(Modifier.fillMaxSize()) {
        Scaffold(
            containerColor = background,
            topBar = {
                TopAppBar(
                    title = {
                        val path = folders.path(draft.folderId)
                        if (isNote && path.isNotEmpty()) {
                            Text(
                                path.joinToString(" / ") { it.name },
                                style = MaterialTheme.typography.titleSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    },
                    colors = TopAppBarDefaults.topAppBarColors(containerColor = background),
                    navigationIcon = {
                        IconButton(onClick = vm::closeEditor) { Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(R.string.back)) }
                    },
                    actions = {
                        if (draft.kind == EntryKind.TODO) {
                            Checkbox(checked = draft.done, onCheckedChange = { vm.toggleDraftDone() }, enabled = !locked)
                        }
                        IconButton(onClick = { finding = !finding }) { Icon(Icons.Filled.Search, stringResource(R.string.find_in_entry)) }
                        if (locked) {
                            IconButton(onClick = { if (!draft.burnt) dialog = "unlock" }, enabled = !draft.burnt) {
                                Icon(Icons.Filled.Lock, stringResource(R.string.read_only))
                            }
                        } else IconButton(onClick = { editing = !editing; selected = null }) {
                            if (editing) Icon(EyeIcon, stringResource(R.string.md_read)) else Icon(Icons.Filled.Edit, stringResource(R.string.md_edit))
                        }
                        var menu by remember { mutableStateOf(false) }
                        Box {
                            IconButton(onClick = { hideKeyboard(); menu = true }) { Icon(Icons.Filled.MoreVert, stringResource(R.string.more)) }
                            DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                                DropdownMenuItem(
                                    text = { Text(stringResource(R.string.links_title)) },
                                    leadingIcon = { Icon(NoteLinkIcon, null) },
                                    onClick = { menu = false; linksOpen = true },
                                )
                                if (isNote) {
                                    DropdownMenuItem(
                                        text = { Text(stringResource(if (draft.pinned) R.string.unpin else R.string.pin)) },
                                        leadingIcon = {
                                            Icon(PinIcon, null, tint = if (draft.pinned) MaterialTheme.colorScheme.primary else LocalContentColor.current)
                                        },
                                        onClick = { menu = false; vm.toggleDraftPinned() },
                                    )
                                    DropdownMenuItem(
                                        text = { Text(stringResource(R.string.color)) },
                                        leadingIcon = { Icon(PaletteIcon, null, tint = tint ?: LocalContentColor.current) },
                                        onClick = { menu = false; dialog = "color" },
                                    )
                                    DropdownMenuItem(
                                        text = { Text(stringResource(R.string.move_to_folder)) },
                                        leadingIcon = { Icon(FolderIcon, null) },
                                        onClick = { menu = false; dialog = "folder" },
                                    )
                                }
                                if (!draft.burnt && (draft.entryId != null || !draft.empty)) {
                                    DropdownMenuItem(
                                        text = { Text(stringResource(R.string.history)) },
                                        leadingIcon = { Icon(RestoreIcon, null) },
                                        onClick = { menu = false; vm.openHistory() },
                                    )
                                    DropdownMenuItem(
                                        text = { Text(stringResource(if (draft.readOnly) R.string.read_only_off else R.string.read_only_on)) },
                                        leadingIcon = { Icon(Icons.Filled.Lock, null) },
                                        onClick = {
                                            menu = false
                                            if (draft.readOnly) dialog = "unlock" else vm.setDraftReadOnly(true)
                                        },
                                    )
                                    DropdownMenuItem(
                                        text = { Text(stringResource(R.string.burn)) },
                                        leadingIcon = {
                                            Icon(
                                                FlameIcon, null,
                                                tint = if (draft.burnAtMs != null || draft.burnOnRead) MaterialTheme.colorScheme.error else LocalContentColor.current,
                                            )
                                        },
                                        onClick = { menu = false; dialog = "burn" },
                                    )
                                }
                                if (draft.entryId != null && !draft.burnt) {
                                    DropdownMenuItem(
                                        text = { Text(stringResource(R.string.to_trash)) },
                                        leadingIcon = { Icon(Icons.Filled.Delete, null) },
                                        onClick = { menu = false; vm.deleteEntry() },
                                    )
                                }
                            }
                        }
                    },
                )
            },
        ) { padding ->
            val meta = when {
                draft.kind == EntryKind.DIARY && draft.diaryDate != null ->
                    LocalDate.ofEpochDay(draft.diaryDate.toLong())
                        .format(DateTimeFormatter.ofPattern("EEEE, d MMMM yyyy", Locale.getDefault())).capitalized()
                draft.updatedMs != null -> stringResource(R.string.edited_at, shortWhen(draft.updatedMs))
                else -> null
            }

            @Composable
            fun header() {
                EntryBanner(draft)
                if (finding) {
                    FindBar(findText, { findText = it }, findHits.count, findHits::hits, ::jump, onClose = { finding = false })
                    Spacer(Modifier.height(8.dp))
                }
                if (draft.conflictBody != null) {
                    Surface(color = MaterialTheme.colorScheme.secondaryContainer, shape = rounded(12.dp)) {
                        Column(Modifier.padding(12.dp)) {
                            Text(stringResource(R.string.conflict), style = MaterialTheme.typography.bodyMedium)
                            TextButton(onClick = vm::appendConflict) { Text(stringResource(R.string.conflict_append)) }
                        }
                    }
                    Spacer(Modifier.height(8.dp))
                }
                if (meta != null) {
                    val isDiary = draft.kind == EntryKind.DIARY
                    Text(
                        meta,
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = if (isDiary && !locked) Modifier.clip(rounded(8.dp)).clickable { dialog = "date" }.padding(vertical = 4.dp) else Modifier,
                    )
                }
            }

            @Composable
            fun attachments() {
                if (ui.attaching) LinearProgressIndicator(Modifier.fillMaxWidth().padding(vertical = 4.dp))
                if (draft.kind == EntryKind.TODO) {
                    TaskSchedule(
                        draft.dueDate, draft.repeat, draft.done,
                        onDue = { if (!locked) { hideKeyboard(); dialog = "due" } },
                        onRepeat = { if (!locked) { hideKeyboard(); dialog = "repeat" } },
                    )
                }
                EntryTags(draft.tags, editable = editing, onAdd = { dialog = "tag" }, onRemove = vm::removeDraftTag)
                AttachmentStrip(
                    loose, ui.playingId, vm::thumbnail, editable = editing, drag = drag,
                    onOpenImage = { viewing = it.attachmentId },
                    onToggleVoice = vm::toggleVoice,
                    onRemove = { removing = it },
                    onOpenVideo = { video = it },
                    onOpenFile = { file = it },
                )
                if (editing && loose.any { it.isImage } && drag.item == null) {
                    Text(
                        stringResource(R.string.strip_drag_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(bottom = 8.dp),
                    )
                }
            }

            if (editing) {
                Column(Modifier.fillMaxSize().padding(padding).imePadding()) {
                    Column(
                        Modifier.weight(1f).fillMaxWidth()
                            .onGloballyPositioned { drag.viewport = it.boundsInRoot() }
                            .verticalScroll(scroll)
                            .padding(horizontal = 20.dp),
                    ) {
                        header()
                        SecureTextField(
                            draft.title, vm::editTitle,
                            stringResource(if (draft.kind == EntryKind.TODO) R.string.task_hint else R.string.title),
                            Modifier.fillMaxWidth(), textSizeSp = title.size ?: 26f, plain = true,
                            typeface = Typeface.create(look.typeface(Part.TITLE), if ((title.weight ?: 700) >= 600) Typeface.BOLD else Typeface.NORMAL),
                            color = title.color,
                        )
                        attachments()
                        DocumentEditor(
                            doc, draft.attachments,
                            hint = stringResource(if (draft.kind == EntryKind.TODO) R.string.task_body_hint else R.string.body),
                            sideHint = stringResource(R.string.side_hint),
                            hideMarkers = ui.appSettings.hideMarkdown,
                            selected = selected,
                            drag = drag,
                            focus = focus,
                            controller = ::controllerFor,
                            loadImage = vm::embedImage,
                            onText = { key, text -> commit(Doc.setText(doc, key, text)) },
                            onSide = { key, text ->
                                val (next, moved) = Doc.setSide(doc, key, text)
                                commit(next)
                                if (moved != null) focus = FocusRequest(moved, 0)
                            },
                            onFocused = { c ->
                                active = c
                                selected = null
                                cell = null
                            },
                            onSelect = ::select,
                            onFocusHandled = {
                                focus = null
                                cellFocus = null
                            },
                            find = find,
                            onDoubleBracket = { c -> linking = c to true },
                            cellFocus = cellFocus,
                            onCell = ::editCell,
                            onCellFocused = { c ->
                                cell = c
                                selected = null
                            },
                            onNextCell = ::nextCell,
                            toggles = toggles,
                        )
                        // Room below the text; a tap there continues the last paragraph.
                        Box(
                            Modifier.fillMaxWidth().height(160.dp).clickable(
                                interactionSource = remember { MutableInteractionSource() }, indication = null,
                            ) {
                                (doc.lastOrNull() as? DocText)?.let { focus = FocusRequest(it.key, it.text.length) }
                            },
                        )
                    }
                    val slash = active?.slashQuery
                    if (insertOpen || slash != null) {
                        InsertMenu(
                            slash ?: "",
                            onPick = ::runInsert,
                            onClose = {
                                insertOpen = false
                                active?.closeSlash()
                            },
                        )
                    }
                    FormatBar(
                        active, words, onAttach = { dialog = "attach" },
                        onInsert = {
                            if (insertOpen || slash != null) {
                                insertOpen = false
                                active?.closeSlash()
                            } else {
                                insertOpen = true
                            }
                        },
                        inserting = insertOpen || slash != null,
                        canUndo = undoLog.isNotEmpty(), canRedo = redoLog.isNotEmpty(),
                        onUndo = ::undo, onRedo = ::redo,
                        onNoteLink = { active?.let { linking = it to false } },
                        onTable = ::insertTable,
                        onHideKeyboard = {
                            insertOpen = false
                            active?.closeSlash()
                            hideKeyboard()
                        },
                        tools = if (focusedTable != null && focusedCell != null) {
                            {
                                TableTools(
                                    focusedTable, focusedCell,
                                    onChange = ::changeTable,
                                    onDelete = {
                                        leaveCell()
                                        commitLayout(Doc.remove(doc, focusedTable.key))
                                    },
                                    onDone = ::leaveCell,
                                )
                            }
                        } else selectedPhoto?.let { p ->
                            {
                                PhotoTools(
                                    p,
                                    onChange = { change -> commitLayout(Doc.update(doc, p.key, change)) },
                                    onOpen = { viewing = p.id },
                                    onToStrip = {
                                        commitLayout(Doc.remove(doc, p.key))
                                        selected = null
                                    },
                                    onDelete = { removing = draft.attachments.firstOrNull { it.attachmentId == p.id } },
                                    onDone = { selected = null },
                                )
                            }
                        },
                    )
                }
            } else {
                Column(
                    Modifier.fillMaxSize().padding(padding)
                        .onGloballyPositioned { readTop = it.positionInWindow().y }
                        .verticalScroll(scroll)
                        .combinedClickable(
                            interactionSource = remember { MutableInteractionSource() }, indication = null,
                            onLongClick = { if (!locked) editing = true },
                        ) { if (!locked) editing = true }
                        .padding(horizontal = 20.dp, vertical = 4.dp),
                ) {
                    header()
                    if (draft.title.isNotBlank()) {
                        FindText(
                            AnnotatedString(draft.title).dimmed(find, MaterialTheme.colorScheme.onSurface.copy(alpha = 0.32f)), find,
                            style = title.on(MaterialTheme.typography.headlineMedium),
                            modifier = Modifier.padding(top = 4.dp, bottom = 12.dp),
                        )
                    }
                    attachments()
                    if (doc.all { it is DocText && it.text.isBlank() }) {
                        Text(stringResource(R.string.md_empty), color = MaterialTheme.colorScheme.outline)
                    } else {
                        DocumentView(
                            doc, draft.attachments, vm::embedImage,
                            onOpen = { viewing = it },
                            onToggleTask = { key, line ->
                                if (!locked) commit(
                                    doc.map { b ->
                                        when {
                                            b is DocText && b.key == key -> b.copy(text = Md.toggleTask(b.text, line))
                                            b is DocPhoto && -b.key == key -> b.copy(side = Md.toggleTask(b.side, line))
                                            b is DocToggle && -b.key == key -> b.copy(body = Md.toggleTask(b.body, line))
                                            else -> b
                                        }
                                    },
                                )
                            },
                            onLink = followLink,
                            find = find,
                            toggles = toggles,
                            onEditAt = { key, offset ->
                                if (!locked) {
                                    editing = true
                                    if (key != Long.MIN_VALUE) focus = FocusRequest(key, offset)
                                }
                            },
                        )
                    }
                    Backlinks(draft.entryId, ui, onOpen = vm::openLinked, onOpenFolder = vm::openFolder)
                    Spacer(Modifier.height(16.dp))
                    Text(
                        pluralStringResource(R.plurals.word_count, words, words),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.outline,
                    )
                    Spacer(Modifier.height(48.dp))
                }
            }
        }
        DragOverlay(drag, vm::thumbnail)
    }
    }
    when (dialog) {
        "color" -> ColorDialog(draft.color, onPick = { vm.setDraftColor(it); dialog = null }, onDismiss = { dialog = null })
        "folder" -> FolderPickerDialog(
            folders, draft.folderId, onPick = { vm.setDraftFolder(it); dialog = null }, onDismiss = { dialog = null },
            onCreate = { dialog = "new-folder" },
        )
        "new-folder" -> NameDialog(R.string.new_folder, "", onDone = { name -> vm.createFolderForDraft(name); dialog = null }, onDismiss = { dialog = "folder" })
        "due" -> DueDialog(draft.dueDate, onPick = { vm.setDraftDue(it); dialog = null }, onDismiss = { dialog = null })
        "repeat" -> RepeatDialog(draft.repeat, draft.dueDate, onPick = { rule, start -> vm.setDraftRepeat(rule, start); dialog = null }, onDismiss = { dialog = null })
        "tag" -> TagDialog(ui.tags, onAdd = { vm.addDraftTag(it); dialog = null }, onDismiss = { dialog = null })
        "burn" -> BurnDialog(
            draft.burnAtMs, draft.burnOnRead,
            onPick = { at, read -> vm.setDraftBurn(at, read); dialog = null },
            onDismiss = { dialog = null },
        )
        "unlock" -> AlertDialog(
            onDismissRequest = { dialog = null },
            icon = { Icon(Icons.Filled.Lock, null) },
            title = { Text(stringResource(R.string.read_only_off)) },
            text = { Text(stringResource(R.string.read_only_off_hint)) },
            confirmButton = { TextButton(onClick = { vm.setDraftReadOnly(false); dialog = null }) { Text(stringResource(R.string.read_only_off_confirm)) } },
            dismissButton = { TextButton(onClick = { dialog = null }) { Text(stringResource(R.string.cancel)) } },
        )
        "date" -> DiaryDateDialog(draft.diaryDate, onPick = { vm.setDraftDiaryDate(it); dialog = null }, onDismiss = { dialog = null })
        "attach" -> AttachDialog(
            onCamera = {
                dialog = null
                if (granted(context, Manifest.permission.CAMERA)) camera = true else cameraPermission.launch(Manifest.permission.CAMERA)
            },
            onGallery = {
                dialog = null
                gallery.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
            },
            onVoice = {
                dialog = null
                if (granted(context, Manifest.permission.RECORD_AUDIO)) recording = true else micPermission.launch(Manifest.permission.RECORD_AUDIO)
            },
            onVideo = {
                dialog = null
                videoPick.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.VideoOnly))
            },
            onFile = {
                dialog = null
                filePick.launch(arrayOf("*/*"))
            },
            onDismiss = { dialog = null },
        )
    }
    if (camera) {
        CameraCapture(onCaptured = { bytes, rotation -> camera = false; vm.attachPhoto(bytes, rotation) }, onClose = { camera = false })
    }
    if (recording) {
        VoiceRecordDialog(onDone = { audio, ms -> recording = false; vm.attachVoice(audio, ms) }, onDismiss = { recording = false })
    }
    ui.cropping?.let { CropDialog(it, onDone = vm::finishCrop, onCancel = vm::cancelCrop) }
    ui.history?.let { HistoryDialog(it, ui.purgeManual, onRestore = if (locked) null else vm::restoreRevision, onDismiss = vm::closeHistory) }
    linking?.let { (field, afterBrackets) ->
        LinkPickerDialog(
            ui.graphNodes(context).filter { it.id != draft.entryId },
            title = R.string.note_link_pick,
            onPick = { n ->
                linking = null
                field.noteLink(n.title, n.id, afterBrackets, n.isFolder)
            },
            onDismiss = { linking = null },
        )
    }
    if (linksOpen) {
        val nodes = ui.graphNodes(context)
        val me = GNode(draft.entryId ?: "", draft.title.ifBlank { stringResource(R.string.untitled) }, draft.kind.node())
        val outgoing = Links.targets(draft.body).filter { it != draft.entryId }
        val incoming = draft.entryId?.let { id -> ui.links.filter { it.toId == id && it.fromId != id }.map { it.fromId }.distinct() }.orEmpty()
        LinksPanel(
            me, outgoing, incoming, nodes,
            savedLinks = ui.links.map { it.fromId to it.toId },
            onAddOut = { n ->
                val field = active
                // A protected entry's own text stays as it is: vm.editBody says so and does nothing.
                if (editing && field != null) field.noteLink(n.title, n.id, false, n.isFolder)
                else vm.editBody(Links.append(draft.body, n.title, n.isFolder, n.id))
            },
            onRemoveOut = { id -> vm.editBody(Links.remove(draft.body, id)) },
            onAddIn = { n -> vm.linkHere(n.id) },
            onRemoveIn = { id -> vm.unlinkHere(id) },
            onToggleOther = vm::toggleLink,
            onOpen = { n ->
                linksOpen = false
                if (n.isFolder) vm.openFolder(n.id) else vm.openLinked(n.id)
            },
            onOpenGraph = draft.entryId?.let { { linksOpen = false; vm.openGraphHere() } },
            onDismiss = { linksOpen = false },
        )
    }
    viewing?.let { id ->
        ImageViewer(
            id, vm::fullImage,
            onSave = draft.attachments.firstOrNull { it.attachmentId == id }?.let { a -> { viewing = null; copying = a } },
            onClose = { viewing = null },
        )
    }
    video?.let { a -> VideoPlayer(a, vm::attachmentBytes, onSave = { video = null; copying = a }, onClose = { video = null }) }
    copying?.let { a ->
        SaveCopyDialog(onConfirm = { copying = null; saveTo.launch(vm.startSaving(a)) }, onDismiss = { copying = null })
    }
    file?.let { a ->
        FileDialog(
            a,
            onOpen = {
                file = null
                scope.launch {
                    val uri = vm.shareUri(a) ?: return@launch
                    val view = Intent(Intent.ACTION_VIEW).setDataAndType(uri, a.mime).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    runCatching { context.startActivity(Intent.createChooser(view, a.name)) }
                }
            },
            onSave = {
                file = null
                saveTo.launch(vm.startSaving(a))
            },
            onDismiss = { file = null },
        )
    }
    removing?.let { a ->
        RemoveAttachmentDialog(onConfirm = { removing = null; selected = null; vm.removeAttachment(a) }, onDismiss = { removing = null })
    }
    pendingLink?.let { url ->
        val safe = url.startsWith("https://") || url.startsWith("http://") || url.startsWith("mailto:")
        AlertDialog(
            onDismissRequest = { pendingLink = null },
            title = { Text(stringResource(R.string.open_link)) },
            text = { Text(if (safe) url else stringResource(R.string.link_blocked, url)) },
            confirmButton = {
                if (safe) {
                    TextButton(onClick = {
                        pendingLink = null
                        runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
                    }) { Text(stringResource(R.string.open)) }
                }
            },
            dismissButton = { TextButton(onClick = { pendingLink = null }) { Text(stringResource(R.string.cancel)) } },
        )
    }
}

private fun join(vararg parts: String) = parts.filter { it.isNotEmpty() }.joinToString("\n")

internal fun EntrySummary.displayTitle(context: Context) =
    title.ifBlank { previewPlain(preview.lineSequence().firstOrNull().orEmpty()) }.ifBlank { context.getString(R.string.untitled) }

/** Entries and folders that link to [entryId], at the bottom of read mode. */
@Composable
private fun Backlinks(entryId: String?, ui: UiState, onOpen: (String) -> Unit, onOpenFolder: (String) -> Unit) {
    if (entryId == null) return
    val context = LocalContext.current
    val from = ui.links.filter { it.toId == entryId }.map { it.fromId }.toSet()
    val nodes = ui.graphNodes(context).filter { it.id in from }
    if (nodes.isEmpty()) return
    Spacer(Modifier.height(24.dp))
    Text(stringResource(R.string.backlinks), style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary)
    Spacer(Modifier.height(6.dp))
    for (n in nodes) {
        Row(
            Modifier.fillMaxWidth().clip(rounded(12.dp))
                .clickable { if (n.isFolder) onOpenFolder(n.id) else onOpen(n.id) }
                .padding(vertical = 10.dp, horizontal = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(if (n.isFolder) FolderIcon else NoteLinkIcon, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(Modifier.width(12.dp))
            Text(n.title, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

/** Picks the day a diary entry belongs to. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun DiaryDateDialog(current: Int?, onPick: (LocalDate) -> Unit, onDismiss: () -> Unit) {
    val state = rememberDatePickerState(initialSelectedDateMillis = (current?.toLong() ?: LocalDate.now().toEpochDay()) * 86_400_000L)
    DatePickerDialog(
        onDismissRequest = onDismiss,
        confirmButton = {
            TextButton(onClick = {
                state.selectedDateMillis?.let { onPick(LocalDate.ofEpochDay(it / 86_400_000L)) } ?: onDismiss()
            }) { Text(stringResource(R.string.save)) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } },
    ) { DatePicker(state, title = { Text(stringResource(R.string.change_date), Modifier.padding(start = 24.dp, top = 16.dp)) }) }
}

/** One step of the entry's undo history. */
private sealed interface EditStep {
    /** Typing in one field; that field keeps the text itself. */
    data class Typing(val field: MdController) : EditStep

    /** A change to the layout (a photo moved, resized, taken out); [doc] is the state before. */
    data class Layout(val doc: List<DocBlock>) : EditStep
}

/**
 * Search field for the open entry. The number of matches is a button: with one match it goes
 * there, with more it lists them to pick from.
 */
@Composable
private fun FindBar(
    text: String,
    onText: (String) -> Unit,
    matches: Int,
    hits: () -> List<FindHits.Hit>,
    onJump: (FindHits.Hit) -> Unit,
    onClose: () -> Unit,
) {
    var list by remember { mutableStateOf<List<FindHits.Hit>>(emptyList()) }
    Surface(shape = rounded(24.dp), color = MaterialTheme.colorScheme.surfaceContainerHigh) {
        Row(Modifier.height(48.dp).padding(start = 16.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Filled.Search, null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(Modifier.width(10.dp))
            SecureTextField(text, onText, stringResource(R.string.find_in_entry), Modifier.weight(1f), textSizeSp = 16f, plain = true)
            if (text.isNotBlank()) {
                Box {
                    TextButton(onClick = {
                        val all = hits()
                        when (all.size) {
                            0 -> Unit
                            1 -> onJump(all[0])
                            else -> list = all
                        }
                    }, enabled = matches > 0) {
                        Text(pluralStringResource(R.plurals.matches, matches, matches), style = MaterialTheme.typography.labelMedium)
                    }
                    DropdownMenu(expanded = list.isNotEmpty(), onDismissRequest = { list = emptyList() }) {
                        for (h in list.take(60)) {
                            DropdownMenuItem(
                                text = {
                                    Text(
                                        buildAnnotatedString {
                                            append(h.before)
                                            withStyle(SpanStyle(fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.primary)) { append(h.match) }
                                            append(h.after)
                                        },
                                        style = MaterialTheme.typography.bodyMedium,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.widthIn(max = 300.dp),
                                    )
                                },
                                onClick = {
                                    list = emptyList()
                                    onJump(h)
                                },
                            )
                        }
                    }
                }
            }
            IconButton(onClick = onClose) { Icon(Icons.Filled.Close, stringResource(R.string.close)) }
        }
    }
}

/** The bar's tools while a photo in the text is selected. */
@Composable
private fun RowScope.PhotoTools(
    p: DocPhoto,
    onChange: ((DocPhoto) -> DocPhoto) -> Unit,
    onOpen: () -> Unit,
    onToStrip: () -> Unit,
    onDelete: () -> Unit,
    onDone: () -> Unit,
) {
    ToggleTool(AlignLeftIcon, R.string.align_left, p.align == MdAlign.START) { onChange { it.copy(align = MdAlign.START) } }
    ToggleTool(AlignCenterIcon, R.string.align_center, p.align == MdAlign.CENTER) { onChange { it.copy(align = MdAlign.CENTER) } }
    ToggleTool(AlignRightIcon, R.string.align_right, p.align == MdAlign.END) { onChange { it.copy(align = MdAlign.END) } }
    VerticalDivider(Modifier.height(24.dp))
    val sizes = listOf(MdSize.S to R.string.size_small, MdSize.M to R.string.size_medium, MdSize.L to R.string.size_large)
    for ((size, label) in sizes) {
        SizeTool(size.name, stringResource(label), p.size == size) { onChange { it.copy(size = size) } }
    }
    VerticalDivider(Modifier.height(24.dp))
    IconTool(EyeIcon, R.string.open, onOpen)
    IconTool(UploadIcon, R.string.embed_remove, onToStrip)
    IconTool(Icons.Filled.Delete, R.string.delete, onDelete)
    IconTool(Icons.Filled.Check, R.string.done, onDone)
}
private fun granted(context: Context, permission: String) =
    ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED

@Composable
private fun AttachDialog(
    onCamera: () -> Unit,
    onGallery: () -> Unit,
    onVoice: () -> Unit,
    onVideo: () -> Unit,
    onFile: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        icon = { Icon(AttachIcon, null) },
        title = { Text(stringResource(R.string.attach)) },
        text = {
            Column {
                AttachRow(CameraIcon, R.string.attach_camera, onCamera)
                AttachRow(ImageIcon, R.string.attach_gallery, onGallery)
                AttachRow(MicIcon, R.string.attach_voice, onVoice)
                AttachRow(VideoIcon, R.string.attach_video, onVideo)
                AttachRow(FileIcon, R.string.attach_file, onFile)
                Spacer(Modifier.height(8.dp))
                Text(stringResource(R.string.attach_hint), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Spacer(Modifier.height(4.dp))
                Text(
                    stringResource(R.string.attach_limit, app.palimpsest.FilePrep.MAX_MB),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } },
    )
}

@Composable
private fun AttachRow(icon: androidx.compose.ui.graphics.vector.ImageVector, label: Int, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clip(rounded(12.dp)).clickable(onClick = onClick).padding(vertical = 12.dp, horizontal = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, null, tint = MaterialTheme.colorScheme.primary)
        Spacer(Modifier.width(16.dp))
        Text(stringResource(label), style = MaterialTheme.typography.bodyLarge)
    }
}
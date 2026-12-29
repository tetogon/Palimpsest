package app.palimpsest.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.zIndex
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.staggeredgrid.LazyVerticalStaggeredGrid
import androidx.compose.foundation.lazy.staggeredgrid.StaggeredGridCells
import androidx.compose.foundation.lazy.staggeredgrid.StaggeredGridItemSpan
import androidx.compose.foundation.lazy.staggeredgrid.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Clear
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.DateRange
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Done
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.palimpsest.AppSettings
import app.palimpsest.R
import app.palimpsest.ui.ThemeCss.Part
import app.palimpsest.ffi.EntryKind
import app.palimpsest.ffi.EntrySummary
import app.palimpsest.ffi.Folder
import java.time.format.DateTimeFormatter
import java.util.Locale

// ---- Sections ------------------------------------------------------------------------------

private data class SectionInfo(val kind: EntryKind, val label: Int, val icon: ImageVector)

private val SECTIONS = listOf(
    SectionInfo(EntryKind.NOTE, R.string.section_notes, Icons.AutoMirrored.Filled.List),
    SectionInfo(EntryKind.DIARY, R.string.section_diary, Icons.Filled.DateRange),
    SectionInfo(EntryKind.TODO, R.string.section_todo, Icons.Filled.CheckCircle),
)

/** Tap opens, long press starts selection; while selecting, a tap toggles. */
internal class Picker(
    val selection: Set<String>,
    private val onOpen: (String) -> Unit,
    private val onToggle: (String) -> Unit,
    private val haptic: () -> Unit,
) {
    val active get() = selection.isNotEmpty()
    fun isPicked(id: String) = id in selection
    fun tap(id: String) = if (active) onToggle(id) else onOpen(id)

    /** Picks [id] without the haptic tick (the caller gave one). */
    fun select(id: String) = onToggle(id)
    fun longPress(id: String) {
        if (!active) haptic()
        onToggle(id)
    }
}

@OptIn(ExperimentalFoundationApi::class)
internal fun Modifier.pickable(picker: Picker, id: String) =
    combinedClickable(onClick = { picker.tap(id) }, onLongClick = { picker.longPress(id) })

@Composable
internal fun rememberPicker(selection: Set<String>, onOpen: (String) -> Unit, onToggle: (String) -> Unit): Picker {
    val haptic = LocalHapticFeedback.current
    return Picker(selection, onOpen, onToggle) { haptic.performHapticFeedback(HapticFeedbackType.LongPress) }
}

private enum class HomeDialog { DELETE, COLOR, MOVE, NEW_FOLDER, NEW_FOLDER_MOVE, SORT, TAG, SEARCH_FOLDER }

@Composable
fun HomeScreen(ui: UiState, vm: AppViewModel) {
    val items = ui.visible()
    val picker = rememberPicker(ui.selection, vm::openEntry, vm::toggleSelect)
    var dialog by remember { mutableStateOf<HomeDialog?>(null) }
    var editFolder by remember { mutableStateOf<Folder?>(null) }
    var movingFolder by remember { mutableStateOf<Folder?>(null) }
    val snackbar = remember { SnackbarHostState() }
    val context = LocalContext.current
    var calendarDay by remember { mutableStateOf(java.time.LocalDate.now()) }
    var taskDay by remember { mutableStateOf(java.time.LocalDate.now()) }
    // The tag list stays folded away until the tag button opens it.
    var tagsOpen by remember { mutableStateOf(false) }
    var editTag by remember { mutableStateOf<app.palimpsest.ffi.TagCount?>(null) }
    // The plus: on notes it offers a note or a folder; on to-dos a tap opens a quick line
    // at the bottom and a long press a whole new task.
    var plusMenu by remember { mutableStateOf(false) }
    var quickTask by remember { mutableStateOf(false) }
    LaunchedEffect(ui.section) { quickTask = false }
    BackHandler(enabled = quickTask) { quickTask = false }
    // Back in a folder goes one level up, as in a file manager.
    val openFolder = ui.folders.firstOrNull { it.folderId == ui.folderFilter }
    val tree = ui.appSettings.notesTree
    BackHandler(enabled = openFolder != null && ui.section == EntryKind.NOTE) {
        if (tree) openFolder?.let { vm.toggleTreeFolder(it.folderId) } else vm.setFolderFilter(openFolder?.parentId)
    }
    BackHandler(enabled = picker.active, onBack = vm::clearSelection)

    // Long press and drag: notes and folders onto folders.
    val drag = remember { DragMove() }
    val homeHaptic = LocalHapticFeedback.current
    drag.accepts = { c, t -> canDrop(c, t, ui.folders) }
    drag.onHover = { homeHaptic.performHapticFeedback(HapticFeedbackType.TextHandleMove) }
    val dropped: (Carried, String) -> Unit = { c, target ->
        val folder = target.takeIf { it != TOP_LEVEL }
        if (target.startsWith(COLUMN_TARGET)) {
            val column = TaskColumn.valueOf(target.removePrefix(COLUMN_TARGET))
            if (c is Carried.Notes) c.ids.forEach { vm.moveTask(it, column) }
            vm.clearSelection()
        } else when (c) {
            is Carried.Notes -> vm.moveNotes(c.ids, folder)
            is Carried.FolderItem -> vm.moveFolder(c.id, folder)
        }
    }
    var origin by remember { mutableStateOf(androidx.compose.ui.geometry.Offset.Zero) }

    val nextDue = ui.nextDue
    val nextDueText = nextDue?.let { stringResource(R.string.next_due, it.title.ifBlank { stringResource(R.string.untitled) }, dueLabel(it.day, today())) }
    LaunchedEffect(nextDue) {
        if (nextDueText != null) {
            snackbar.showSnackbar(nextDueText)
            vm.nextDueShown()
        }
    }
    LaunchedEffect(ui.justTrashed) {
        val n = ui.justTrashed.size
        if (n > 0) {
            val result = snackbar.showSnackbar(
                context.resources.getQuantityString(R.plurals.moved_to_trash, n, n),
                actionLabel = context.getString(R.string.undo),
                duration = SnackbarDuration.Long,
            )
            if (result == SnackbarResult.ActionPerformed) vm.undoTrash() else vm.trashMessageShown()
        }
    }

    Box(Modifier.fillMaxSize().onGloballyPositioned { origin = it.positionInRoot() }) {
    Scaffold(
        snackbarHost = { SnackbarHost(snackbar) },
        topBar = {
            if (picker.active) {
                SelectionBar(ui.selection.size, vm::clearSelection, vm::selectAll) { close ->
                    if (ui.section == EntryKind.NOTE) {
                        MenuAction(close, R.string.move_to_folder, FolderIcon) { dialog = HomeDialog.MOVE }
                        MenuAction(close, R.string.pin, PinIcon, vm::togglePinSelected)
                        MenuAction(close, R.string.color, PaletteIcon) { dialog = HomeDialog.COLOR }
                    }
                    MenuAction(close, R.string.add_tag, TagIcon) { dialog = HomeDialog.TAG }
                    HorizontalDivider()
                    MenuAction(close, R.string.to_trash, Icons.Filled.Delete, vm::trashSelected)
                }
            } else {
                Themed(Part.INPUT) {
                    SearchBar(
                        ui.query, vm::setQuery, vm::openSettings, vm::lock,
                        tagsOpen = tagsOpen, activeTags = activeTags(ui.query).size, onTags = { tagsOpen = !tagsOpen },
                        onSort = { dialog = HomeDialog.SORT }, onTrash = vm::openTrash, onGraph = vm::openGraph,
                        notesTree = tree.takeIf { ui.section == EntryKind.NOTE }, onNotesTree = vm::setNotesTree,
                    )
                }
            }
        },
        bottomBar = {
            if (quickTask && ui.section == EntryKind.TODO) {
                val due = when (ui.appSettings.todoView) {
                    AppSettings.TodoView.TODAY -> today()
                    AppSettings.TodoView.CALENDAR -> taskDay.toEpochDay().toInt()
                    else -> null
                }
                QuickTaskBar(onAdd = { vm.quickAddTodo(it, due) }, onClose = { quickTask = false })
            } else NavigationBar {
                for (s in SECTIONS) {
                    NavigationBarItem(
                        selected = ui.section == s.kind,
                        onClick = { vm.setSection(s.kind) },
                        icon = { Icon(s.icon, null) },
                        label = { Text(stringResource(s.label)) },
                    )
                }
            }
        },
        floatingActionButton = {
            if (!picker.active && !quickTask) {
                Box {
                    PlusButton(
                        onClick = {
                            when (ui.section) {
                                EntryKind.NOTE -> plusMenu = true
                                EntryKind.TODO -> quickTask = true
                                EntryKind.DIARY -> vm.newEntry(EntryKind.DIARY, if (ui.appSettings.diaryCalendar) calendarDay else null)
                            }
                        },
                        onLongClick = when (ui.section) {
                            EntryKind.NOTE -> { { vm.newEntry(EntryKind.NOTE) } }
                            EntryKind.TODO -> { { vm.newEntry(EntryKind.TODO) } }
                            EntryKind.DIARY -> null
                        },
                    )
                    DropdownMenu(expanded = plusMenu, onDismissRequest = { plusMenu = false }) {
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.plus_note)) },
                            leadingIcon = { Icon(Icons.Filled.Edit, null) },
                            onClick = { plusMenu = false; vm.newEntry(EntryKind.NOTE) },
                        )
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.plus_folder)) },
                            leadingIcon = { Icon(FolderIcon, null) },
                            onClick = { plusMenu = false; dialog = HomeDialog.NEW_FOLDER },
                        )
                    }
                }
            }
        },
    ) { padding ->
        // The three sections side by side: tap below or swipe across the list.
        val sectionIndex = SECTIONS.indexOfFirst { it.kind == ui.section }.coerceAtLeast(0)
        val pager = rememberPagerState(initialPage = sectionIndex) { SECTIONS.size }
        // While searching the pager is not shown; it comes back on the section last chosen.
        val searching = ui.query.isNotBlank()
        LaunchedEffect(sectionIndex, searching) {
            if (!searching && pager.currentPage != sectionIndex) pager.animateScrollToPage(sectionIndex)
        }
        LaunchedEffect(pager) {
            snapshotFlow { pager.settledPage }.collect { page ->
                if (SECTIONS[page].kind != vm.ui.value.section) vm.setSection(SECTIONS[page].kind)
            }
        }
        Column(Modifier.fillMaxSize().padding(padding)) {
            if (tagsOpen) {
                TagPanel(ui.tags, ui.query, vm::toggleTagFilter, onEdit = { editTag = it })
            } else {
                ActiveTagRow(ui.query, vm::toggleTagFilter)
            }
            if (searching) {
                SearchScopeRow(ui, vm::setSearchKind, onFolder = { dialog = HomeDialog.SEARCH_FOLDER }, onAnyFolder = { vm.setSearchFolder(null) })
                Box(Modifier.weight(1f)) {
                    if (items.isEmpty()) EmptyState(Icons.Filled.Search, R.string.no_results, null)
                    else SearchResults(items, ui.folders, ui.query, picker, vm::setDone)
                }
            } else HorizontalPager(
                pager,
                modifier = Modifier.weight(1f),
                userScrollEnabled = ui.appSettings.swipeSections && !picker.active,
                key = { SECTIONS[it].kind.name },
            ) { page ->
                val kind = SECTIONS[page].kind
                val pageItems = if (kind == ui.section) items else ui.copy(section = kind).visible()
                Column(Modifier.fillMaxSize()) {
                    if (kind == EntryKind.NOTE && !tree) {
                        FolderRow(
                            ui.folders, ui.folderFilter, vm::setFolderFilter,
                            onNew = { dialog = HomeDialog.NEW_FOLDER }, onEdit = { editFolder = it },
                            onReorder = vm::reorderFolders,
                            drag = drag, onDrop = dropped,
                        )
                        FolderPath(ui.folders.path(ui.folderFilter), vm::setFolderFilter)
                    }
                    val calendar = kind == EntryKind.DIARY && ui.appSettings.diaryCalendar
                    if (kind == EntryKind.TODO) TodoViewChips(ui.appSettings.todoView, vm::setTodoView)
                    if (kind == EntryKind.DIARY) {
                        Row(Modifier.padding(horizontal = 16.dp, vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Chip(stringResource(R.string.diary_timeline), !calendar, icon = SortIcon, onClick = { vm.setDiaryCalendar(false) })
                            Chip(stringResource(R.string.diary_calendar), calendar, icon = Icons.Filled.DateRange, onClick = { vm.setDiaryCalendar(true) })
                        }
                    }
                    Box(Modifier.weight(1f)) {
                        when {
                            pageItems.isEmpty() && ui.query.isNotBlank() -> EmptyState(Icons.Filled.Search, R.string.no_results, null)
                            kind == EntryKind.NOTE && tree -> NotesTree(
                                remember(ui.entries, ui.folders, ui.openFolders, ui.appSettings.sort) { ui.treeRows() },
                                current = ui.folderFilter, picker = picker,
                                onTop = vm::treeTop, onToggleFolder = vm::toggleTreeFolder, onEditFolder = { editFolder = it },
                                drag = drag, onDrop = dropped,
                            )
                            kind == EntryKind.NOTE -> NotesGrid(
                                pageItems, picker, vm::thumbnail,
                                folders = if (ui.folderFilter != null && ui.query.isBlank()) ui.folders.filter { it.parentId == ui.folderFilter } else emptyList(),
                                allFolders = ui.folders,
                                onOpenFolder = vm::setFolderFilter,
                                onEditFolder = { editFolder = it },
                                drag = drag,
                                onDrop = dropped,
                                selection = ui.selection,
                            )
                            calendar -> DiaryCalendar(pageItems, picker, calendarDay, { calendarDay = it }, onWrite = { vm.newEntry(EntryKind.DIARY, it) })
                            kind == EntryKind.DIARY -> DiaryTimeline(pageItems, picker)
                            ui.query.isNotBlank() -> TodoList(pageItems, picker, vm::setDone, follow = quickTask)
                            else -> when (ui.appSettings.todoView) {
                                AppSettings.TodoView.LIST -> TodoList(pageItems, picker, vm::setDone, follow = quickTask)
                                AppSettings.TodoView.TODAY -> TodayTasks(pageItems, picker, vm::setDone)
                                AppSettings.TodoView.CALENDAR -> TaskCalendar(
                                    pageItems, picker, taskDay, { taskDay = it }, vm::setDone,
                                    onAdd = { vm.newTask(it.toEpochDay().toInt()) },
                                )
                                AppSettings.TodoView.BOARD -> TaskBoard(pageItems, picker, drag, dropped)
                            }
                        }
                    }
                }
            }
        }
    }
    DragGhost(drag, origin)
    }

    val close = { dialog = null }
    when (dialog) {
        HomeDialog.COLOR -> ColorDialog(current = null, onPick = { vm.colorSelected(it); close() }, onDismiss = close)
        HomeDialog.MOVE -> FolderPickerDialog(
            ui.folders, current = null, onPick = { vm.moveSelected(it); close() }, onDismiss = close,
            onCreate = { dialog = HomeDialog.NEW_FOLDER_MOVE },
        )
        HomeDialog.NEW_FOLDER_MOVE -> NameDialog(R.string.new_folder, "", onDone = { vm.moveSelectedToNewFolder(it); close() }, onDismiss = { dialog = HomeDialog.MOVE })
        HomeDialog.NEW_FOLDER -> NameDialog(R.string.new_folder, "", onDone = { vm.createFolder(it); close() }, onDismiss = close)
        HomeDialog.SORT -> SortDialog(ui.appSettings.sort, onPick = { vm.setSort(it); close() }, onDismiss = close)
        HomeDialog.TAG -> TagDialog(ui.tags, onAdd = { vm.tagSelected(it); close() }, onDismiss = close)
        HomeDialog.SEARCH_FOLDER -> FolderPickerDialog(
            ui.folders, current = ui.searchFolder, onPick = { vm.setSearchFolder(it); close() }, onDismiss = close,
            title = R.string.search_in_folder, none = R.string.search_any_folder,
        )
        HomeDialog.DELETE, null -> Unit
    }
    editTag?.let { t ->
        TagEditDialog(
            t,
            onRename = { vm.renameTag(t.name, it); editTag = null },
            onDelete = { vm.deleteTag(t.name); editTag = null },
            onDismiss = { editTag = null },
        )
    }
    editFolder?.let { f ->
        FolderEditDialog(
            f,
            onRename = { vm.renameFolder(f.folderId, it); editFolder = null },
            onDelete = { vm.deleteFolder(f.folderId); editFolder = null },
            onMove = { movingFolder = f; editFolder = null },
            onDismiss = { editFolder = null },
        )
    }
    movingFolder?.let { f ->
        FolderPickerDialog(
            ui.folders, current = f.parentId,
            onPick = { vm.moveFolder(f.folderId, it); movingFolder = null },
            onDismiss = { movingFolder = null },
            exclude = ui.folders.subtree(f.folderId),
            title = R.string.move_folder,
            none = R.string.top_level,
        )
    }
}

@Composable
private fun SearchBar(
    query: String,
    onQuery: (String) -> Unit,
    onSettings: () -> Unit,
    onLock: () -> Unit,
    onSort: () -> Unit,
    onTrash: () -> Unit,
    onGraph: () -> Unit,
    tagsOpen: Boolean,
    activeTags: Int,
    onTags: () -> Unit,
    /** Whether notes show as a tree; null where there is no choice. */
    notesTree: Boolean?,
    onNotesTree: (Boolean) -> Unit,
) {
    var menu by remember { mutableStateOf(false) }
    val style = look[Part.INPUT]
    Surface(
        modifier = Modifier.fillMaxWidth().statusBarsPadding().padding(horizontal = 16.dp, vertical = 8.dp),
        shape = style.shape(28.dp),
        color = style.background ?: MaterialTheme.colorScheme.surfaceContainerHigh,
        border = style.stroke(),
    ) {
        Row(Modifier.height(56.dp).padding(start = 16.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Filled.Search, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(Modifier.width(12.dp))
            SecureTextField(query, onQuery, stringResource(R.string.search_hint), Modifier.weight(1f), textSizeSp = 16f, plain = true)
            if (query.isNotEmpty()) {
                IconButton(onClick = { onQuery("") }) { Icon(Icons.Filled.Clear, stringResource(R.string.clear_search)) }
            }
            IconButton(onClick = onTags) {
                BadgedBox(badge = { if (activeTags > 0) Badge { Text("$activeTags") } }) {
                    Icon(
                        TagIcon, stringResource(R.string.tags),
                        tint = if (tagsOpen || activeTags > 0) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            IconButton(onClick = onLock) { Icon(Icons.Filled.Lock, stringResource(R.string.lock)) }
            Box {
                IconButton(onClick = { menu = true }) { Icon(Icons.Filled.MoreVert, stringResource(R.string.more)) }
                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.sort)) },
                        leadingIcon = { Icon(SortIcon, null) },
                        onClick = { menu = false; onSort() },
                    )
                    if (notesTree != null) {
                        DropdownMenuItem(
                            text = { Text(stringResource(if (notesTree) R.string.notes_as_cards else R.string.notes_as_tree)) },
                            leadingIcon = { Icon(if (notesTree) BoardIcon else Icons.AutoMirrored.Filled.List, null) },
                            onClick = { menu = false; onNotesTree(!notesTree) },
                        )
                    }
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.graph)) },
                        leadingIcon = { Icon(GraphIcon, null) },
                        onClick = { menu = false; onGraph() },
                    )
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.trash)) },
                        leadingIcon = { Icon(Icons.Filled.Delete, null) },
                        onClick = { menu = false; onTrash() },
                    )
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.settings)) },
                        leadingIcon = { Icon(Icons.Filled.Settings, null) },
                        onClick = { menu = false; onSettings() },
                    )
                }
            }
        }
    }
}

@Composable
private fun MenuAction(close: () -> Unit, label: Int, icon: ImageVector, action: () -> Unit) = DropdownMenuItem(
    text = { Text(stringResource(label)) },
    leadingIcon = { Icon(icon, null) },
    onClick = { close(); action() },
)

/**
 * Replaces the search bar while entries are selected: how many, [actions] as icons, and the
 * rest behind the three dots, "select all" first. [menu] gets a function closing the menu.
 */
@Composable
internal fun SelectionBar(
    count: Int,
    onClose: () -> Unit,
    onSelectAll: () -> Unit,
    actions: @Composable () -> Unit = {},
    menu: @Composable (close: () -> Unit) -> Unit = {},
) {
    Surface(
        modifier = Modifier.fillMaxWidth().statusBarsPadding().padding(horizontal = 16.dp, vertical = 8.dp),
        shape = rounded(28.dp),
        color = MaterialTheme.colorScheme.primaryContainer,
        contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
    ) {
        Row(Modifier.height(56.dp).padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onClose) { Icon(Icons.Filled.Close, stringResource(R.string.cancel)) }
            Text(
                pluralStringResource(R.plurals.selected_count, count, count),
                style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.weight(1f),
                maxLines = 1,
            )
            actions()
            var open by remember { mutableStateOf(false) }
            Box {
                IconButton(onClick = { open = true }) { Icon(Icons.Filled.MoreVert, stringResource(R.string.more)) }
                DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.select_all)) },
                        leadingIcon = { Icon(SelectAllIcon, null) },
                        onClick = { open = false; onSelectAll() },
                    )
                    menu { open = false }
                }
            }
        }
    }
}

@Composable
internal fun EmptyState(icon: ImageVector, title: Int, hint: Int?) {
    Column(
        Modifier.fillMaxSize().padding(32.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Icon(icon, null, Modifier.size(56.dp), tint = MaterialTheme.colorScheme.outline)
        Spacer(Modifier.height(16.dp))
        Text(stringResource(title), style = MaterialTheme.typography.titleMedium, textAlign = TextAlign.Center)
        if (hint != null) {
            Spacer(Modifier.height(4.dp))
            Text(
                stringResource(hint),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
        }
    }
}

/** Small tick in the corner of a selected item. */
@Composable
internal fun PickedBadge(modifier: Modifier = Modifier) {
    Icon(Icons.Filled.CheckCircle, null, modifier = modifier.size(22.dp), tint = MaterialTheme.colorScheme.primary)
}

// ---- Folders -------------------------------------------------------------------------------

/**
 * Chips of the top-level folders; the one holding the open folder is selected. Folders inside
 * are cards in the grid. Long press and drag moves a folder along the row; long press without
 * moving opens it for renaming, moving or deleting.
 */
@Composable
private fun FolderRow(
    all: List<Folder>,
    current: String?,
    onSelect: (String?) -> Unit,
    onNew: () -> Unit,
    onEdit: (Folder) -> Unit,
    onReorder: (List<String>) -> Unit,
    drag: DragMove,
    onDrop: (Carried, String) -> Unit,
) {
    val folders = remember(all) { all.filter { it.parentId == null } }
    val drop by rememberUpdatedState(onDrop)
    val bounds = remember { mutableMapOf<String, androidx.compose.ui.geometry.Rect>() }
    val pullOut = with(LocalDensity.current) { 44.dp.toPx() }
    val top = all.path(current).firstOrNull()?.folderId
    // One state for the whole life of the row: a drag's handler must keep seeing it after a
    // swap. It follows the folders from outside whenever no drag is going on.
    var order by remember { mutableStateOf(folders) }
    var dragging by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(folders) { if (dragging == null) order = folders }
    val saved by rememberUpdatedState(folders)
    val edit by rememberUpdatedState(onEdit)
    val reorder by rememberUpdatedState(onReorder)
    var offset by remember { mutableFloatStateOf(0f) }
    var moved by remember { mutableStateOf(false) }
    val widths = remember { mutableMapOf<String, Float>() }
    val density = LocalDensity.current
    val gap = with(density) { 8.dp.toPx() }
    val slop = with(density) { 10.dp.toPx() }
    val haptic = LocalHapticFeedback.current
    Row(
        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState(), enabled = dragging == null).padding(horizontal = 16.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Box(Modifier.dropTarget(drag, TOP_LEVEL).dropLift(drag.hover == TOP_LEVEL)) {
            Chip(stringResource(R.string.all_notes), current == null, onClick = { onSelect(null) }, hot = drag.hover == TOP_LEVEL)
        }
        for (f in order) {
            key(f.folderId) {
                val lifted = dragging == f.folderId
                Box(
                    Modifier
                        .onGloballyPositioned {
                            widths[f.folderId] = it.size.width.toFloat()
                            bounds[f.folderId] = it.boundsInRoot()
                        }
                        .dropTarget(drag, f.folderId)
                        .dropLift(drag.hover == f.folderId)
                        .zIndex(if (lifted) 1f else 0f)
                        .graphicsLayer {
                            translationX = if (lifted) offset else 0f
                            scaleX = if (lifted) 1.08f else 1f
                            scaleY = if (lifted) 1.08f else 1f
                            shadowElevation = if (lifted) 10f else 0f
                        }
                        .pointerInput(f.folderId) { detectTapGestures(onTap = { onSelect(f.folderId) }) }
                        // Keyed by the folder only: a key that changed with the order restarted the
                        // handler at every swap and so cancelled the drag.
                        .pointerInput(f.folderId) {
                            // Pulled up or down out of the row, the chip is carried onto a folder.
                            var free = false
                            var start = androidx.compose.ui.geometry.Offset.Zero
                            var total = androidx.compose.ui.geometry.Offset.Zero
                            detectDragGesturesAfterLongPress(
                                onDragStart = { at ->
                                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                    dragging = f.folderId
                                    offset = 0f
                                    moved = false
                                    free = false
                                    start = (bounds[f.folderId]?.topLeft ?: androidx.compose.ui.geometry.Offset.Zero) + at
                                    total = androidx.compose.ui.geometry.Offset.Zero
                                },
                                onDrag = { change, amount ->
                                    change.consume()
                                    total += amount
                                    if (free) {
                                        drag.move(amount)
                                        return@detectDragGesturesAfterLongPress
                                    }
                                    if (kotlin.math.abs(total.y) > pullOut) {
                                        free = true
                                        moved = true
                                        dragging = null
                                        offset = 0f
                                        order = saved
                                        drag.start(Carried.FolderItem(f.folderId, f.name), start + total)
                                        return@detectDragGesturesAfterLongPress
                                    }
                                    offset += amount.x
                                    if (kotlin.math.abs(offset) > slop) moved = true
                                    val i = order.indexOfFirst { it.folderId == f.folderId }
                                    val me = order.getOrNull(i) ?: return@detectDragGesturesAfterLongPress
                                    val next = order.getOrNull(i + 1)
                                    val prev = order.getOrNull(i - 1)
                                    if (next != null && offset > (widths[next.folderId] ?: 0f) / 2 + gap) {
                                        offset -= (widths[next.folderId] ?: 0f) + gap
                                        order = order.toMutableList().also { it[i] = next; it[i + 1] = me }
                                    } else if (prev != null && offset < -((widths[prev.folderId] ?: 0f) / 2 + gap)) {
                                        offset += (widths[prev.folderId] ?: 0f) + gap
                                        order = order.toMutableList().also { it[i] = prev; it[i - 1] = me }
                                    }
                                },
                                onDragEnd = {
                                    if (free) {
                                        free = false
                                        drag.end()?.let { (c, target) -> drop(c, target) }
                                        return@detectDragGesturesAfterLongPress
                                    }
                                    dragging = null
                                    offset = 0f
                                    val current = order.firstOrNull { it.folderId == f.folderId } ?: f
                                    when {
                                        !moved -> edit(current)
                                        order.map { it.folderId } != saved.map { it.folderId } -> reorder(order.map { it.folderId })
                                    }
                                },
                                onDragCancel = {
                                    if (free) drag.cancel()
                                    free = false
                                    dragging = null
                                    offset = 0f
                                    order = saved
                                },
                            )
                        },
                ) {
                    Chip(folderLabel(f), top == f.folderId, icon = FolderIcon, onClick = null, hot = drag.hover == f.folderId)
                }
            }
        }
        Chip(stringResource(R.string.new_folder), false, icon = Icons.Filled.Add, onClick = onNew)
    }
}

private fun folderLabel(f: Folder) = if (f.noteCount > 0u) "${f.name}  ${f.noteCount}" else f.name

/** Where the open folder is, once it is below the top level: each step opens that folder. */
@Composable
private fun FolderPath(path: List<Folder>, onSelect: (String?) -> Unit) {
    if (path.size < 2) return
    Row(
        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        path.forEachIndexed { i, f ->
            val last = i == path.lastIndex
            if (i > 0) Text("›", Modifier.padding(horizontal = 4.dp), color = MaterialTheme.colorScheme.outline)
            Text(
                f.name,
                style = MaterialTheme.typography.labelLarge,
                color = if (last) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.primary,
                fontWeight = if (last) FontWeight.SemiBold else null,
                maxLines = 1,
                modifier = Modifier
                    .clip(rounded(8.dp))
                    .let { if (last) it else it.clickable { onSelect(f.folderId) } }
                    .padding(horizontal = 4.dp, vertical = 6.dp),
            )
        }
    }
}

/**
 * A folder inside the open one: tap opens it; long press renames, moves or deletes it, or,
 * held and dragged, carries it into another folder. Notes and folders drop into it.
 */
@Composable
private fun FolderCard(
    f: Folder,
    subfolders: Int,
    onOpen: () -> Unit,
    onEdit: () -> Unit,
    drag: DragMove,
    onDrop: (Carried, String) -> Unit,
) {
    val style = look[Part.FOLDER]
    val shape = style.shape(16.dp)
    val colors = MaterialTheme.colorScheme
    val hot = drag.hover == f.folderId
    val carried = (drag.carried as? Carried.FolderItem)?.id == f.folderId
    Surface(
        shape = shape,
        color = if (hot) colors.primaryContainer else style.background ?: colors.surfaceContainerLow,
        border = if (hot) BorderStroke(2.dp, colors.primary) else style.stroke(BorderStroke(1.dp, colors.outlineVariant)),
        modifier = Modifier
            .dropTarget(drag, f.folderId)
            .dropLift(hot)
            .graphicsLayer { alpha = if (carried) 0.4f else 1f }
            .clip(shape)
            .carryable(
                drag, f.folderId,
                onTap = onOpen,
                onHold = onEdit,
                carry = { Carried.FolderItem(f.folderId, f.name) },
                onDrop = onDrop,
                holdOnRelease = true,
            ),
    ) {
        Column(Modifier.fillMaxWidth().padding(14.dp)) {
            Icon(FolderIcon, null, Modifier.size(32.dp), tint = colors.primary)
            Spacer(Modifier.height(10.dp))
            Text(f.name, style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Spacer(Modifier.height(4.dp))
            val res = LocalContext.current.resources
            val parts = listOfNotNull(
                f.noteCount.toInt().takeIf { it > 0 }?.let { res.getQuantityString(R.plurals.notes_count, it, it) },
                subfolders.takeIf { it > 0 }?.let { res.getQuantityString(R.plurals.folders_count, it, it) },
            )
            Text(
                parts.joinToString(" · ").ifEmpty { stringResource(R.string.folder_empty) },
                style = MaterialTheme.typography.labelSmall,
                color = colors.onSurfaceVariant.copy(alpha = 0.8f),
                maxLines = 1,
            )
        }
    }
}

/** [onClick] null: the chip only draws, its parent handles touches (dragging folders). */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun Chip(
    label: String,
    selected: Boolean,
    icon: ImageVector? = null,
    onClick: (() -> Unit)?,
    onLongClick: (() -> Unit)? = null,
    /** Something is held over it, to be dropped in. */
    hot: Boolean = false,
) {
    val shape = rounded(12.dp)
    val colors = MaterialTheme.colorScheme
    Surface(
        shape = shape,
        color = when {
            hot -> colors.primary
            selected -> colors.secondaryContainer
            else -> Color.Transparent
        },
        contentColor = when {
            hot -> colors.onPrimary
            selected -> colors.onSecondaryContainer
            else -> colors.onSurfaceVariant
        },
        border = if (selected || hot) null else BorderStroke(1.dp, colors.outlineVariant),
        modifier = Modifier.clip(shape).let { m -> if (onClick != null) m.combinedClickable(onClick = onClick, onLongClick = onLongClick) else m },
    ) {
        Row(Modifier.height(36.dp).padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            if (icon != null) {
                Icon(icon, null, Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
            }
            Text(label, style = MaterialTheme.typography.labelLarge, maxLines = 1)
        }
    }
}

// ---- Notes: staggered grid of cards, pinned first ------------------------------------------

@Composable
private fun NotesGrid(
    items: List<EntrySummary>,
    picker: Picker,
    loadThumb: suspend (String) -> android.graphics.Bitmap?,
    folders: List<Folder> = emptyList(),
    allFolders: List<Folder> = emptyList(),
    onOpenFolder: (String) -> Unit = {},
    onEditFolder: (Folder) -> Unit = {},
    drag: DragMove = remember { DragMove() },
    onDrop: (Carried, String) -> Unit = { _, _ -> },
    selection: Set<String> = emptySet(),
) {
    val untitled = stringResource(R.string.untitled)
    // Held and dragged: the selected notes, with this one.
    val carry = { e: EntrySummary ->
        Carried.Notes((selection + e.entryId).toList(), e.title.ifBlank { e.preview.lineSequence().firstOrNull().orEmpty() }.ifBlank { untitled })
    }
    if (items.isEmpty() && folders.isEmpty()) return EmptyState(Icons.AutoMirrored.Filled.List, R.string.empty_notes, R.string.empty_notes_hint)
    val pinned = items.filter { it.pinned }
    val others = items.filter { !it.pinned }
    LazyVerticalStaggeredGrid(
        columns = StaggeredGridCells.Adaptive(160.dp),
        contentPadding = PaddingValues(start = 12.dp, end = 12.dp, top = 4.dp, bottom = 96.dp),
        verticalItemSpacing = 10.dp,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        items(folders, key = { "f-" + it.folderId }) { f ->
            Themed(Part.FOLDER) {
                FolderCard(
                    f, allFolders.count { it.parentId == f.folderId },
                    onOpen = { onOpenFolder(f.folderId) }, onEdit = { onEditFolder(f) },
                    drag = drag, onDrop = onDrop,
                )
            }
        }
        if (pinned.isNotEmpty()) {
            item(key = "h-pinned", span = StaggeredGridItemSpan.FullLine) { GridHeader(R.string.pinned) }
            items(pinned, key = { it.entryId }) { e -> Themed(Part.CARD, on = noteColor(e.color) == null) { NoteCard(e, picker, loadThumb, drag, { carry(e) }, onDrop) } }
            if (others.isNotEmpty()) {
                item(key = "h-others", span = StaggeredGridItemSpan.FullLine) { GridHeader(R.string.others) }
            }
        }
        items(others, key = { it.entryId }) { e -> Themed(Part.CARD, on = noteColor(e.color) == null) { NoteCard(e, picker, loadThumb, drag, { carry(e) }, onDrop) } }
    }
}

@Composable
private fun GridHeader(text: Int) {
    Text(
        stringResource(text),
        style = MaterialTheme.typography.labelLarge,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(start = 4.dp, top = 8.dp),
    )
}

@Composable
private fun NoteCard(
    e: EntrySummary,
    picker: Picker,
    loadThumb: suspend (String) -> android.graphics.Bitmap?,
    drag: DragMove,
    carry: () -> Carried,
    onDrop: (Carried, String) -> Unit,
) {
    val picked = picker.isPicked(e.entryId)
    val carried = (drag.carried as? Carried.Notes)?.ids?.contains(e.entryId) == true
    val style = look[Part.CARD]
    val shape = style.shape(16.dp)
    val tint = noteColor(e.color)
    Surface(
        shape = shape,
        color = when {
            picked -> MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.6f)
            tint != null -> tint
            else -> style.background ?: Color.Transparent
        },
        border = when {
            picked -> BorderStroke(2.dp, MaterialTheme.colorScheme.primary)
            tint != null -> null
            else -> style.stroke(BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant))
        },
        modifier = Modifier
            .graphicsLayer { alpha = if (carried) 0.4f else 1f }
            .clip(shape)
            .carryable(
                drag, e.entryId,
                onTap = { picker.tap(e.entryId) },
                // Selects it at once; dragging then carries the whole selection.
                onHold = { if (!picker.isPicked(e.entryId)) picker.select(e.entryId) },
                carry = carry,
                onDrop = onDrop,
            ),
    ) {
        Box {
          Column {
            val photo = e.attachments.firstOrNull { it.isImage && it.hasThumbnail }
            if (photo != null) {
                val ratio = if (photo.width > 0 && photo.height > 0) (photo.width.toFloat() / photo.height).coerceIn(0.75f, 1.8f) else 1.3f
                Thumbnail(photo.attachmentId, loadThumb, Modifier.fillMaxWidth().aspectRatio(ratio))
            }
            Column(Modifier.fillMaxWidth().padding(14.dp)) {
                if (e.title.isNotBlank()) {
                    Text(
                        e.title,
                        style = MaterialTheme.typography.titleMedium,
                        maxLines = 3,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(end = 20.dp),
                    )
                }
                if (e.preview.isNotBlank()) {
                    if (e.title.isNotBlank()) Spacer(Modifier.height(6.dp))
                    PreviewText(e.preview, MaterialTheme.typography.bodyMedium, MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 10)
                }
                if (e.title.isBlank() && e.preview.isBlank()) {
                    Text(stringResource(R.string.untitled), color = MaterialTheme.colorScheme.outline)
                }
                if (e.tags.isNotEmpty()) {
                    Spacer(Modifier.height(8.dp))
                    Text(
                        e.tags.take(4).joinToString("  ") { "#$it" },
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.tertiary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Spacer(Modifier.height(10.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        shortWhen(e.updatedMs) + if (e.hasConflict) "  ⚠" else "",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.8f),
                        modifier = Modifier.weight(1f),
                    )
                    EntryFlags(e, Modifier.padding(end = 6.dp))
                    val voices = e.attachments.count { it.isAudio }
                    val photos = e.attachments.count { it.isImage }
                    if (photos > 1) MediaBadge(ImageIcon, photos)
                    if (voices > 0) MediaBadge(MicIcon, voices)
                }
            }
          }
            when {
                picked -> PickedBadge(Modifier.align(Alignment.TopEnd).padding(8.dp))
                e.pinned -> Icon(
                    PinIcon, null,
                    Modifier.align(Alignment.TopEnd).padding(10.dp).size(16.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

// ---- Search: one list over every section --------------------------------------------------

/** Where the search looks: every section or one (with counts), and a folder with its subfolders. */
@Composable
private fun SearchScopeRow(ui: UiState, onKind: (EntryKind?) -> Unit, onFolder: () -> Unit, onAnyFolder: () -> Unit) {
    val all = ui.searchResults(kind = null)
    Row(
        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Chip("${stringResource(R.string.search_everywhere)}  ${all.size}", ui.searchKind == null, onClick = { onKind(null) })
        for (s in SECTIONS) {
            val n = all.count { it.kind == s.kind }
            if (n == 0 && ui.searchKind != s.kind) continue
            Chip("${stringResource(s.label)}  $n", ui.searchKind == s.kind, icon = s.icon, onClick = { onKind(s.kind) })
        }
        if (ui.folders.isNotEmpty()) {
            val folder = ui.folders.firstOrNull { it.folderId == ui.searchFolder }
            Chip(
                folder?.name ?: stringResource(R.string.search_any_folder), folder != null, icon = FolderIcon,
                onClick = onFolder, onLongClick = if (folder != null) onAnyFolder else null,
            )
            if (folder != null) {
                IconButton(onClick = onAnyFolder, modifier = Modifier.size(32.dp)) {
                    Icon(Icons.Filled.Close, stringResource(R.string.search_any_folder), Modifier.size(18.dp))
                }
            }
        }
    }
}

private fun kindIcon(kind: EntryKind) = SECTIONS.first { it.kind == kind }.icon

@Composable
private fun SearchResults(
    items: List<EntrySummary>,
    folders: List<Folder>,
    query: String,
    picker: Picker,
    onSetDone: (String, Boolean) -> Unit,
) {
    val terms = remember(query) { Md.findTerms(query) }
    LazyColumn(contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 96.dp)) {
        items(items, key = { it.entryId }) { e -> Themed(Part.CARD) { SearchRow(e, folders, terms, picker, onSetDone) } }
    }
}

/** [text] with the [ranges] (UTF-16 [start, end) pairs) in full colour and bold, the rest faded. */
private fun marked(text: String, ranges: List<IntRange>, strong: Color): androidx.compose.ui.text.AnnotatedString =
    androidx.compose.ui.text.buildAnnotatedString {
        append(text)
        for (r in ranges) {
            if (r.first < 0 || r.last >= text.length || r.isEmpty()) continue
            addStyle(androidx.compose.ui.text.SpanStyle(color = strong, fontWeight = FontWeight.SemiBold), r.first, r.last + 1)
        }
    }

@Composable
private fun SearchRow(e: EntrySummary, folders: List<Folder>, terms: List<String>, picker: Picker, onSetDone: (String, Boolean) -> Unit) {
    val picked = picker.isPicked(e.entryId)
    val style = look[Part.CARD]
    val shape = style.shape(16.dp)
    val strong = MaterialTheme.colorScheme.onSurface
    Surface(
        shape = shape,
        color = if (picked) MaterialTheme.colorScheme.primaryContainer else style.background ?: MaterialTheme.colorScheme.surfaceContainerLow,
        border = if (picked) BorderStroke(2.dp, MaterialTheme.colorScheme.primary) else style.stroke(),
        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp).clip(shape).pickable(picker, e.entryId),
    ) {
        Row(Modifier.padding(start = 6.dp, end = 14.dp, top = 6.dp, bottom = 12.dp)) {
            if (e.kind == EntryKind.TODO) {
                Checkbox(checked = e.done, onCheckedChange = { if (!picker.active) onSetDone(e.entryId, it) else picker.tap(e.entryId) })
            } else {
                Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) {
                    Icon(kindIcon(e.kind), null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            Column(Modifier.weight(1f).padding(top = 6.dp)) {
                val title = e.title.ifBlank { previewPlain(e.preview.lineSequence().firstOrNull().orEmpty()) }
                if (title.isNotBlank()) {
                    Text(
                        marked(title, Md.findRanges(title, terms), strong),
                        style = MaterialTheme.typography.titleMedium,
                        textDecoration = if (e.done) TextDecoration.LineThrough else null,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                } else {
                    Text(stringResource(R.string.untitled), style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.outline)
                }
                val snippet = e.snippet
                if (snippet != null) {
                    val ranges = snippet.marks.chunked(2).filter { it.size == 2 }.map { it[0].toInt() until it[1].toInt() }
                    Text(
                        marked(snippet.text, ranges, strong),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 3,
                        overflow = TextOverflow.Ellipsis,
                    )
                } else {
                    val rest = if (e.title.isBlank()) e.preview.lineSequence().drop(1).joinToString("\n") else e.preview
                    if (rest.isNotBlank()) {
                        PreviewText(rest, MaterialTheme.typography.bodyMedium, MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2)
                    }
                }
                Spacer(Modifier.height(6.dp))
                val where = folders.path(e.folderId).joinToString(" / ") { it.name }
                val date = if (e.kind == EntryKind.DIARY) {
                    day(e.diaryDate, e.createdMs).format(DateTimeFormatter.ofPattern("d MMM yyyy", Locale.getDefault()))
                } else shortWhen(e.updatedMs)
                Text(
                    listOf(date, where, e.tags.take(3).joinToString(" ") { "#$it" }).filter { it.isNotBlank() }.joinToString("  ·  "),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.8f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (picked) PickedBadge(Modifier.padding(top = 8.dp))
        }
    }
}

// ---- Diary: timeline grouped by month ------------------------------------------------------

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun DiaryTimeline(items: List<EntrySummary>, picker: Picker) {
    if (items.isEmpty()) return EmptyState(Icons.Filled.DateRange, R.string.empty_diary, R.string.empty_diary_hint)
    val months = DateTimeFormatter.ofPattern("LLLL yyyy", Locale.getDefault())
    val byMonth = items
        .sortedWith(compareByDescending<EntrySummary> { day(it.diaryDate, it.createdMs) }.thenByDescending { it.createdMs })
        .groupBy { day(it.diaryDate, it.createdMs).withDayOfMonth(1) }
    LazyColumn(contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 96.dp)) {
        for ((month, entries) in byMonth) {
            stickyHeader(key = "m$month") {
                Surface(color = MaterialTheme.colorScheme.surface, modifier = Modifier.fillMaxWidth()) {
                    Text(
                        month.format(months).capitalized(),
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.padding(top = 16.dp, bottom = 8.dp),
                    )
                }
            }
            items(entries, key = { it.entryId }) { e -> Themed(Part.CARD) { DiaryRow(e, picker) } }
        }
    }
}

@Composable
internal fun DiaryRow(e: EntrySummary, picker: Picker) {
    val date = day(e.diaryDate, e.createdMs)
    val picked = picker.isPicked(e.entryId)
    val style = look[Part.CARD]
    val shape = style.shape(16.dp)
    Surface(
        shape = shape,
        color = if (picked) MaterialTheme.colorScheme.primaryContainer else style.background ?: MaterialTheme.colorScheme.surfaceContainerLow,
        border = if (picked) BorderStroke(2.dp, MaterialTheme.colorScheme.primary) else style.stroke(),
        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp).clip(shape).pickable(picker, e.entryId),
    ) {
        Row(Modifier.padding(14.dp)) {
            Column(Modifier.width(48.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                Text(date.dayOfMonth.toString(), style = MaterialTheme.typography.headlineMedium)
                Text(
                    date.format(DateTimeFormatter.ofPattern("EE", Locale.getDefault())).uppercase(),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                val title = e.title.ifBlank { previewPlain(e.preview.lineSequence().firstOrNull().orEmpty()) }
                    .ifBlank { stringResource(R.string.untitled) }
                Text(title, style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                val rest = if (e.title.isBlank()) e.preview.lineSequence().drop(1).joinToString("\n") else e.preview
                if (rest.isNotBlank()) {
                    PreviewText(rest, MaterialTheme.typography.bodyMedium, MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 3)
                }
                EntryFlags(e, Modifier.padding(top = 4.dp))
            }
            if (picked) PickedBadge()
        }
    }
}

// ---- To-do: open first, done below ----------------------------------------------------------

@Composable
private fun TodoList(
    items: List<EntrySummary>,
    picker: Picker,
    onSetDone: (String, Boolean) -> Unit,
    /** Tasks are being added from the quick line: the list scrolls to each new one. */
    follow: Boolean = false,
) {
    // What is due today or was due before comes first, oldest first; the rest keep their order.
    val today = today()
    val open = items.filter { !it.done }.sortedWith(
        compareBy<EntrySummary> { e -> e.dueDate?.takeIf { it <= today } ?: Int.MAX_VALUE },
    )
    val done = items.filter { it.done }
    val list = rememberLazyListState()
    val known = remember { HashSet<String>() }
    val seen = remember { mutableStateOf(false) }
    LaunchedEffect(items.map { it.entryId }) {
        val fresh = open.indexOfFirst { it.entryId !in known }
        val first = !seen.value
        known.addAll(items.map { it.entryId })
        seen.value = true
        if (follow && !first && fresh >= 0) list.animateScrollToItem(fresh)
    }
    LazyColumn(state = list, contentPadding = PaddingValues(start = 8.dp, end = 8.dp, top = 4.dp, bottom = 96.dp)) {
        if (items.isEmpty()) {
            item(key = "empty") {
                Box(Modifier.fillMaxWidth().height(320.dp)) {
                    EmptyState(Icons.Filled.CheckCircle, R.string.empty_todo, R.string.empty_todo_hint)
                }
            }
        }
        items(open, key = { it.entryId }) { e -> Box(Modifier.animateItem()) { TodoRow(e, picker, onSetDone) } }
        if (done.isNotEmpty()) {
            item(key = "done-header") {
                Text(
                    stringResource(R.string.done_header, done.size),
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(start = 16.dp, top = 20.dp, bottom = 4.dp),
                )
            }
            items(done, key = { it.entryId }) { e -> Box(Modifier.animateItem()) { TodoRow(e, picker, onSetDone) } }
        }
    }
}

/**
 * The plus at the bottom right. A long press does the longer thing (a whole new note or
 * task); a tap the quick one.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun PlusButton(onClick: () -> Unit, onLongClick: (() -> Unit)?) {
    val haptic = LocalHapticFeedback.current
    val style = look[Part.BUTTON]
    val shape = style.shape(16.dp)
    val ink = MaterialTheme.colorScheme.onPrimaryContainer
    Surface(
        shape = shape,
        color = style.background ?: MaterialTheme.colorScheme.primaryContainer,
        contentColor = style.text(ink) ?: ink,
        border = style.stroke(),
        shadowElevation = 6.dp,
        modifier = Modifier.size(56.dp),
    ) {
        Box(
            Modifier.fillMaxSize().combinedClickable(
                onClick = onClick,
                onLongClick = onLongClick?.let { f -> { haptic.performHapticFeedback(HapticFeedbackType.LongPress); f() } },
            ),
            contentAlignment = Alignment.Center,
        ) { Icon(Icons.Filled.Add, stringResource(R.string.new_entry)) }
    }
}

/** A line above the keyboard for tasks one after another: Enter adds and keeps it open. */
@Composable
private fun QuickTaskBar(onAdd: (String) -> Unit, onClose: () -> Unit) {
    var text by remember { mutableStateOf("") }
    val add = {
        if (text.isNotBlank()) onAdd(text)
        text = ""
    }
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainer,
        tonalElevation = 3.dp,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            Modifier.windowInsetsPadding(WindowInsets.ime.union(WindowInsets.navigationBars)).padding(start = 8.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = onClose) { Icon(Icons.Filled.Close, stringResource(R.string.close)) }
            Surface(shape = rounded(16.dp), color = MaterialTheme.colorScheme.surfaceContainerHigh, modifier = Modifier.weight(1f)) {
                Box(Modifier.padding(horizontal = 16.dp, vertical = 2.dp)) {
                    SecureTextField(text, { text = it }, stringResource(R.string.new_task_hint), Modifier.fillMaxWidth(), plain = true, autoFocus = true, onDone = add)
                }
            }
            IconButton(onClick = add, enabled = text.isNotBlank()) { Icon(Icons.Filled.Add, stringResource(R.string.add)) }
        }
    }
}

@Composable
internal fun TodoRow(e: EntrySummary, picker: Picker, onSetDone: (String, Boolean) -> Unit) {
    val picked = picker.isPicked(e.entryId)
    val shape = rounded(12.dp)
    Surface(
        shape = shape,
        color = if (picked) MaterialTheme.colorScheme.primaryContainer else Color.Transparent,
        modifier = Modifier.fillMaxWidth().clip(shape).pickable(picker, e.entryId),
    ) {
        Row(Modifier.padding(horizontal = 4.dp, vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
            Checkbox(
                checked = e.done,
                onCheckedChange = { if (!picker.active) onSetDone(e.entryId, it) else picker.tap(e.entryId) },
            )
            Column(Modifier.weight(1f).padding(vertical = 10.dp)) {
                Text(
                    e.title.ifBlank { stringResource(R.string.untitled) },
                    style = MaterialTheme.typography.bodyLarge,
                    textDecoration = if (e.done) TextDecoration.LineThrough else null,
                    color = if (e.done) MaterialTheme.colorScheme.outline else MaterialTheme.colorScheme.onSurface,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                if (e.preview.isNotBlank() && e.checksTotal == 0u) {
                    PreviewText(e.preview.lineSequence().first(), MaterialTheme.typography.bodySmall, MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
                }
                if (e.checksTotal > 0u || (e.doing && !e.done) || e.readOnly || e.burnAtMs != null || e.burnOnRead) {
                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 4.dp)) {
                        TaskProgress(e.checksDone, e.checksTotal, Modifier.padding(end = 10.dp))
                        if (e.doing && !e.done) {
                            Text(
                                stringResource(R.string.board_doing),
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.tertiary,
                                modifier = Modifier.padding(end = 10.dp),
                            )
                        }
                        EntryFlags(e)
                    }
                }
                val due = e.dueDate
                if (due != null && !e.done) {
                    val today = today()
                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 2.dp)) {
                        val color = if (overdue(due, e.done, today)) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary
                        Icon(EventIcon, null, Modifier.size(14.dp), tint = color)
                        Spacer(Modifier.width(4.dp))
                        Text(dueLabel(due, today), style = MaterialTheme.typography.labelMedium, color = color)
                        e.repeat?.let { r ->
                            Spacer(Modifier.width(10.dp))
                            Icon(RepeatIcon, null, Modifier.size(14.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                            Spacer(Modifier.width(4.dp))
                            Text(repeatLabel(r), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
                        }
                    }
                }
            }
            if (picked) PickedBadge(Modifier.padding(end = 8.dp))
        }
    }
}

// ---- Dialogs ---------------------------------------------------------------------------------

/** Palette of the 8 card colours plus "none". `current` null = several notes, nothing ticked. */
@Composable
internal fun ColorDialog(current: Int?, onPick: (Int) -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.color)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                for (row in (0..NOTE_COLORS).chunked(3)) {
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        for (c in row) {
                            val fill = noteColor(c) ?: MaterialTheme.colorScheme.surfaceContainerHigh
                            Surface(
                                shape = RoundedCornerShape(50),
                                color = fill,
                                border = BorderStroke(
                                    if (c == current) 3.dp else 1.dp,
                                    if (c == current) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant,
                                ),
                                modifier = Modifier.size(56.dp).clip(RoundedCornerShape(50)).combinedClickableOnce { onPick(c) },
                            ) {
                                if (c == 0) {
                                    Box(contentAlignment = Alignment.Center) {
                                        Icon(Icons.Filled.Clear, stringResource(R.string.no_color))
                                    }
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } },
    )
}

@OptIn(ExperimentalFoundationApi::class)
private fun Modifier.combinedClickableOnce(onClick: () -> Unit) = combinedClickable(onClick = onClick)

/**
 * [none] ("no folder") plus the folder tree, indented, without [exclude]. `current` null =
 * several notes, nothing ticked.
 */
@Composable
internal fun FolderPickerDialog(
    folders: List<Folder>,
    current: String?,
    onPick: (String?) -> Unit,
    onDismiss: () -> Unit,
    exclude: Set<String> = emptySet(),
    title: Int = R.string.move_to_folder,
    none: Int = R.string.no_folder,
    /** Offers a new folder at the end of the list. */
    onCreate: (() -> Unit)? = null,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(title)) },
        text = {
            LazyColumn {
                item {
                    PickRow(stringResource(none), null, selected = false) { onPick(null) }
                }
                items(folders.filter { it.folderId !in exclude }, key = { it.folderId }) { f ->
                    Box(Modifier.padding(start = (16 * minOf(f.depth.toInt(), 6)).dp)) {
                        PickRow(f.name, FolderIcon, selected = f.folderId == current) { onPick(f.folderId) }
                    }
                }
                if (onCreate != null) {
                    item { PickRow(stringResource(R.string.new_folder), Icons.Filled.Add, selected = false, onClick = onCreate) }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } },
    )
}

@Composable
private fun PickRow(label: String, icon: ImageVector?, selected: Boolean, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clip(rounded(12.dp)).combinedClickableOnce(onClick).padding(vertical = 12.dp, horizontal = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (icon != null) Icon(icon, null, tint = MaterialTheme.colorScheme.onSurfaceVariant) else Spacer(Modifier.size(24.dp))
        Spacer(Modifier.width(16.dp))
        Text(
            label,
            style = MaterialTheme.typography.bodyLarge,
            color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.weight(1f),
        )
        if (selected) Icon(Icons.Filled.Done, null, tint = MaterialTheme.colorScheme.primary)
    }
}

@Composable
internal fun NameDialog(title: Int, initial: String, onDone: (String) -> Unit, onDismiss: () -> Unit) {
    var name by remember { mutableStateOf(initial) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(title)) },
        text = {
            Surface(shape = rounded(16.dp), color = MaterialTheme.colorScheme.surfaceContainerHigh) {
                Box(Modifier.padding(horizontal = 16.dp, vertical = 4.dp)) {
                    SecureTextField(name, { name = it }, stringResource(R.string.folder_name), Modifier.fillMaxWidth(), plain = true, onDone = { onDone(name) })
                }
            }
        },
        confirmButton = { TextButton(onClick = { onDone(name) }, enabled = name.isNotBlank()) { Text(stringResource(R.string.save)) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } },
    )
}

@Composable
private fun FolderEditDialog(folder: Folder, onRename: (String) -> Unit, onDelete: () -> Unit, onMove: () -> Unit, onDismiss: () -> Unit) {
    var name by remember { mutableStateOf(folder.name) }
    var confirmDelete by remember { mutableStateOf(false) }
    if (confirmDelete) {
        AlertDialog(
            onDismissRequest = { confirmDelete = false },
            text = { Text(stringResource(R.string.delete_folder_confirm, folder.name)) },
            confirmButton = { TextButton(onClick = onDelete) { Text(stringResource(R.string.delete), color = MaterialTheme.colorScheme.error) } },
            dismissButton = { TextButton(onClick = { confirmDelete = false }) { Text(stringResource(R.string.cancel)) } },
        )
        return
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        icon = { Icon(FolderIcon, null) },
        title = { Text(stringResource(R.string.folder)) },
        text = {
            Column {
                Surface(shape = rounded(16.dp), color = MaterialTheme.colorScheme.surfaceContainerHigh) {
                    Box(Modifier.padding(horizontal = 16.dp, vertical = 4.dp)) {
                        SecureTextField(name, { name = it }, stringResource(R.string.folder_name), Modifier.fillMaxWidth(), plain = true)
                    }
                }
                Spacer(Modifier.height(8.dp))
                TextButton(onClick = onMove) {
                    Icon(FolderIcon, null, Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text(stringResource(R.string.move_folder))
                }
            }
        },
        confirmButton = { TextButton(onClick = { onRename(name) }, enabled = name.isNotBlank()) { Text(stringResource(R.string.save)) } },
        dismissButton = {
            TextButton(onClick = { confirmDelete = true }) { Text(stringResource(R.string.delete_folder), color = MaterialTheme.colorScheme.error) }
        },
    )
}

@Composable
private fun SortDialog(current: AppSettings.SortOrder, onPick: (AppSettings.SortOrder) -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        icon = { Icon(SortIcon, null) },
        title = { Text(stringResource(R.string.sort)) },
        text = {
            Column {
                for ((order, label) in listOf(
                    AppSettings.SortOrder.UPDATED to R.string.sort_updated,
                    AppSettings.SortOrder.CREATED to R.string.sort_created,
                    AppSettings.SortOrder.TITLE to R.string.sort_title,
                )) {
                    PickRow(stringResource(label), null, selected = order == current) { onPick(order) }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } },
    )
}

@Composable
private fun MediaBadge(icon: ImageVector, count: Int) {
    Icon(icon, null, Modifier.size(14.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
    if (count > 1) {
        Text("$count", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
    Spacer(Modifier.width(6.dp))
}
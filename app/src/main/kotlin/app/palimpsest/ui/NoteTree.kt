package app.palimpsest.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.palimpsest.R
import app.palimpsest.ffi.EntryKind
import app.palimpsest.ffi.EntrySummary
import app.palimpsest.ffi.Folder

// Notes as a file manager shows files: folders and notes in one tree, a row each.

/** One row of the tree; [depth] is how many folders it is in. */
sealed interface TreeRow {
    val depth: Int

    data class Dir(val folder: Folder, override val depth: Int, val open: Boolean) : TreeRow

    data class Note(val entry: EntrySummary, override val depth: Int) : TreeRow
}

/**
 * The rows on show: in every folder its subfolders come first, then its notes; what is in a
 * closed folder is left out. A note whose folder is gone is at the top.
 */
fun UiState.treeRows(): List<TreeRow> {
    val known = folders.mapTo(HashSet()) { it.folderId }
    val inside = folders.groupBy { f -> f.parentId?.takeIf { it in known } }
    val notes = entries.filter { it.kind == EntryKind.NOTE && it.trashedMs == null }
        .sortedWith(listOrder())
        .groupBy { e -> e.folderId?.takeIf { it in known } }
    val rows = ArrayList<TreeRow>()
    fun add(parent: String?, depth: Int) {
        for (f in inside[parent].orEmpty()) {
            val open = f.folderId in openFolders
            rows += TreeRow.Dir(f, depth, open)
            if (open) add(f.folderId, depth + 1)
        }
        for (e in notes[parent].orEmpty()) rows += TreeRow.Note(e, depth)
    }
    add(null, 0)
    return rows
}

/**
 * Tap on a folder of the tree. Opened, it becomes the current one: new notes and folders go
 * into it. Closed, it hands that over to its parent if the current one was in it, and notes
 * hidden with it are no longer selected, so nothing out of sight is moved or deleted.
 */
fun UiState.toggleFolder(id: String): UiState {
    if (id !in openFolders) return copy(openFolders = openFolders + id, folderFilter = id)
    val hidden = folders.subtree(id)
    val gone = entries.filter { it.folderId in hidden }.mapTo(HashSet()) { it.entryId }
    return copy(
        openFolders = openFolders - id,
        folderFilter = if (folderFilter in hidden) folders.firstOrNull { it.folderId == id }?.parentId else folderFilter,
        selection = selection - gone,
    )
}

@Composable
internal fun NotesTree(
    rows: List<TreeRow>,
    /** Where new notes go; null: the top. */
    current: String?,
    picker: Picker,
    onTop: () -> Unit,
    onToggleFolder: (String) -> Unit,
    onEditFolder: (Folder) -> Unit,
    drag: DragMove,
    onDrop: (Carried, String) -> Unit,
) {
    Column(Modifier.fillMaxSize()) {
        // The top level stays in place while the tree scrolls: things are dropped out of
        // their folders here, and a tap makes new notes go to the top again.
        TreeLine(
            depth = 0, icon = Icons.AutoMirrored.Filled.List, title = stringResource(R.string.section_notes),
            current = current == null, hot = drag.hover == TOP_LEVEL,
            modifier = Modifier.padding(horizontal = 8.dp).dropTarget(drag, TOP_LEVEL).clip(RowShape).clickable(onClick = onTop),
        )
        if (rows.isEmpty()) {
            EmptyState(Icons.AutoMirrored.Filled.List, R.string.empty_notes, R.string.empty_notes_hint)
            return@Column
        }
        val untitled = stringResource(R.string.untitled)
        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(start = 8.dp, end = 8.dp, bottom = 96.dp)) {
            items(rows, key = { if (it is TreeRow.Dir) "f-" + it.folder.folderId else (it as TreeRow.Note).entry.entryId }) { row ->
                when (row) {
                    is TreeRow.Dir -> {
                        val f = row.folder
                        TreeLine(
                            depth = row.depth, icon = FolderIcon, title = f.name, open = row.open,
                            count = f.noteCount.toInt(),
                            current = current == f.folderId, hot = drag.hover == f.folderId,
                            faded = (drag.carried as? Carried.FolderItem)?.id == f.folderId,
                            modifier = Modifier.dropTarget(drag, f.folderId).clip(RowShape).carryable(
                                drag, f.folderId,
                                onTap = { onToggleFolder(f.folderId) },
                                onHold = { onEditFolder(f) },
                                carry = { Carried.FolderItem(f.folderId, f.name) },
                                onDrop = onDrop,
                                holdOnRelease = true,
                            ),
                        )
                    }
                    is TreeRow.Note -> {
                        val e = row.entry
                        val title = e.title.ifBlank { previewPlain(e.preview.lineSequence().firstOrNull().orEmpty()) }.ifBlank { untitled }
                        TreeLine(
                            depth = row.depth, icon = FileIcon, title = title,
                            detail = listOf(shortWhen(e.updatedMs) + if (e.hasConflict) "  ⚠" else "", e.tags.take(3).joinToString(" ") { "#$it" })
                                .filter { it.isNotBlank() }.joinToString("  ·  "),
                            entry = e, picked = picker.isPicked(e.entryId),
                            faded = (drag.carried as? Carried.Notes)?.ids?.contains(e.entryId) == true,
                            modifier = Modifier.clip(RowShape).carryable(
                                drag, e.entryId,
                                onTap = { picker.tap(e.entryId) },
                                onHold = { if (!picker.isPicked(e.entryId)) picker.select(e.entryId) },
                                carry = { Carried.Notes((picker.selection + e.entryId).toList(), title) },
                                onDrop = onDrop,
                            ),
                        )
                    }
                }
            }
        }
    }
}

private val RowShape @Composable get() = rounded(12.dp)

/** Deeper than this the rows no longer move to the right: there would be no room for names. */
private const val MAX_INDENT = 8

/** [open]: null for what cannot be opened in place. */
@Composable
private fun TreeLine(
    depth: Int,
    icon: ImageVector,
    title: String,
    modifier: Modifier,
    detail: String = "",
    open: Boolean? = null,
    count: Int = 0,
    current: Boolean = false,
    hot: Boolean = false,
    picked: Boolean = false,
    faded: Boolean = false,
    entry: EntrySummary? = null,
) {
    val colors = MaterialTheme.colorScheme
    Surface(
        shape = RowShape,
        color = when {
            hot || picked -> colors.primaryContainer
            current -> colors.secondaryContainer
            else -> entry?.let { noteColor(it.color) } ?: Color.Transparent
        },
        modifier = modifier.fillMaxWidth().graphicsLayer { alpha = if (faded) 0.4f else 1f },
    ) {
        Row(
            Modifier.heightIn(min = 48.dp).padding(start = (18 * minOf(depth, MAX_INDENT)).dp, end = 12.dp, top = 6.dp, bottom = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(Modifier.size(24.dp)) {
                if (open != null) Icon(if (open) ToggleOpenIcon else ToggleClosedIcon, null, tint = colors.onSurfaceVariant)
            }
            Icon(icon, null, Modifier.size(22.dp), tint = if (entry == null) colors.primary else colors.onSurfaceVariant)
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    title,
                    style = MaterialTheme.typography.bodyLarge,
                    fontWeight = if (entry == null) FontWeight.SemiBold else null,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (detail.isNotEmpty()) {
                    Text(detail, style = MaterialTheme.typography.labelSmall, color = colors.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
            if (count > 0) Text("$count", style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant)
            if (entry != null) {
                EntryFlags(entry, Modifier.padding(start = 8.dp))
                if (picked) PickedBadge(Modifier.padding(start = 8.dp))
                else if (entry.pinned) Icon(PinIcon, stringResource(R.string.pinned), Modifier.padding(start = 8.dp).size(16.dp), tint = colors.onSurfaceVariant)
            }
        }
    }
}

package app.palimpsest.ui

import android.content.Context
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import app.palimpsest.R
import app.palimpsest.ffi.EntryKind

/**
 * Links in Markdown text: `[label](note:<id>)` to an entry, `[label](folder:<id>)` to a
 * folder. Entries keep them in their body, folders in theirs (a folder has no other text).
 */
object Links {
    private val LINK = Regex("""\[([^\]\n]*)]\((note|folder):([0-9a-f]{32})\)""")

    /** Ids linked from [text], in order, without repeats. */
    fun targets(text: String): List<String> = LINK.findAll(text).map { it.groupValues[3] }.distinct().toList()

    /** A link that fits in Markdown: no brackets or line breaks in the label. */
    fun link(label: String, folder: Boolean, id: String): String {
        val clean = label.replace(Regex("""[\[\]\n]+"""), " ").replace(Regex(""" {2,}"""), " ").trim().ifEmpty { "…" }
        return "[$clean](${if (folder) "folder" else "note"}:$id)"
    }

    /** [text] with a link to [id] on a line of its own at the end. */
    fun append(text: String, label: String, folder: Boolean, id: String): String =
        text.trimEnd().let { if (it.isEmpty()) "" else "$it\n\n" } + link(label, folder, id)

    /** Every link to [id] removed: one alone on its line goes with the line, one inside text leaves its words. */
    fun remove(text: String, id: String): String {
        val one = Regex("""\[([^\]\n]*)]\((?:note|folder):$id\)""")
        return text.split('\n')
            .filterNot { one.matches(it.trim()) }
            .joinToString("\n") { one.replace(it) { m -> m.groupValues[1] } }
            .replace(Regex("""\n{3,}"""), "\n\n")
            .trimEnd()
    }

    /** Folder links as plain words, for files outside the app. */
    fun unlinkFolders(text: String): String =
        Regex("""\[([^\]\n]*)]\(folder:[0-9a-f]{32}\)""").replace(text) { it.groupValues[1] }
}

/** What a dot in the graph stands for. */
enum class NodeKind { NOTE, DIARY, TODO, FOLDER }

/** An entry or a folder, as the graph and the link lists show it. */
data class GNode(val id: String, val title: String, val kind: NodeKind) {
    val isFolder get() = kind == NodeKind.FOLDER
}

fun EntryKind.node() = when (this) {
    EntryKind.NOTE -> NodeKind.NOTE
    EntryKind.DIARY -> NodeKind.DIARY
    EntryKind.TODO -> NodeKind.TODO
}

/** Every live entry and every folder. */
fun UiState.graphNodes(context: Context): List<GNode> =
    allEntries.filter { it.trashedMs == null }.map { GNode(it.entryId, it.displayTitle(context), it.kind.node()) } +
        folders.map { GNode(it.folderId, it.name, NodeKind.FOLDER) }

@Composable
internal fun kindLabel(kind: NodeKind) = stringResource(
    when (kind) {
        NodeKind.NOTE -> R.string.section_notes
        NodeKind.DIARY -> R.string.section_diary
        NodeKind.TODO -> R.string.section_todo
        NodeKind.FOLDER -> R.string.folder
    },
)

/** Search the entries and folders and pick one. */
@Composable
internal fun LinkPickerDialog(nodes: List<GNode>, title: Int, onPick: (GNode) -> Unit, onDismiss: () -> Unit) {
    var query by remember { mutableStateOf("") }
    val terms = Md.findTerms(query)
    val shown = nodes.filter { n -> terms.isEmpty() || Md.countMatches(n.title, terms) > 0 }.take(80)
    AlertDialog(
        onDismissRequest = onDismiss,
        icon = { Icon(NoteLinkIcon, null) },
        title = { Text(stringResource(title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Surface(shape = RoundedCornerShape(16.dp), color = MaterialTheme.colorScheme.surfaceContainerHigh) {
                    Box(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp)) {
                        SecureTextField(query, { query = it }, stringResource(R.string.note_link_search), Modifier.fillMaxWidth(), plain = true)
                    }
                }
                LazyColumn(Modifier.height(320.dp)) {
                    items(shown, key = { it.id }) { n -> NodeRow(n, onClick = { onPick(n) }) }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } },
    )
}

@Composable
private fun NodeRow(n: GNode, onClick: () -> Unit, trailing: (@Composable () -> Unit)? = null) {
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).clickable(onClick = onClick).padding(vertical = 8.dp, horizontal = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(if (n.isFolder) FolderIcon else NoteLinkIcon, null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            Text(n.title, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(kindLabel(n.kind), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        trailing?.invoke()
    }
}

/**
 * The links of the entry being edited, both ways, as two lists or as a graph of its
 * neighbours. Links from it change its text (saved with the entry); links to it change the
 * other entry or folder at once.
 */
@Composable
internal fun LinksPanel(
    me: GNode,
    outgoing: List<String>,
    incoming: List<String>,
    nodes: List<GNode>,
    savedLinks: List<Pair<String, String>>,
    onAddOut: (GNode) -> Unit,
    onRemoveOut: (String) -> Unit,
    onAddIn: (GNode) -> Unit,
    onRemoveIn: (String) -> Unit,
    onToggleOther: (String, String) -> Unit,
    onOpen: (GNode) -> Unit,
    /** The whole graph, on this entry; null while the entry is not saved yet. */
    onOpenGraph: (() -> Unit)?,
    onDismiss: () -> Unit,
) {
    var graph by remember { mutableStateOf(false) }
    var tab by remember { mutableIntStateOf(0) }
    var picking by remember { mutableStateOf<Int?>(null) }
    val byId = remember(nodes) { nodes.associateBy { it.id } }
    val outNodes = outgoing.mapNotNull(byId::get)
    val inNodes = incoming.mapNotNull(byId::get)
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surface) {
            Column(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding()) {
                Row(Modifier.fillMaxWidth().padding(4.dp), verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = onDismiss) { Icon(Icons.Filled.Close, stringResource(R.string.close)) }
                    Text(
                        me.title,
                        style = MaterialTheme.typography.titleLarge,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    if (onOpenGraph != null) {
                        TextButton(onClick = onOpenGraph) { Text(stringResource(R.string.links_open_graph)) }
                    }
                    IconButton(onClick = { graph = !graph }) {
                        if (graph) Icon(Icons.AutoMirrored.Filled.List, stringResource(R.string.links_list))
                        else Icon(GraphIcon, stringResource(R.string.links_graph))
                    }
                }
                if (graph) {
                    val near = (listOf(me) + outNodes + inNodes).distinctBy { it.id }
                    val ids = near.map { it.id }.toSet()
                    val edges = outNodes.map { me.id to it.id } + inNodes.map { it.id to me.id } +
                        savedLinks.filter { (a, b) -> a != me.id && b != me.id && a in ids && b in ids }
                    val placed = remember { HashMap<String, Offset>() }
                    var fit by remember { mutableIntStateOf(0) }
                    Box(Modifier.weight(1f).fillMaxWidth()) {
                        ForceGraph(
                            near, edges, placed, fit,
                            onOpen = { id -> byId[id]?.let(onOpen) },
                            onToggle = { a, b ->
                                when (me.id) {
                                    a -> if (b in outgoing || b in incoming) {
                                        if (b in outgoing) onRemoveOut(b)
                                        if (b in incoming) onRemoveIn(b)
                                    } else byId[b]?.let(onAddOut)
                                    b -> if (a in outgoing || a in incoming) {
                                        if (a in outgoing) onRemoveOut(a)
                                        if (a in incoming) onRemoveIn(a)
                                    } else byId[a]?.let(onAddIn)
                                    else -> onToggleOther(a, b)
                                }
                            },
                        )
                    }
                    Row(Modifier.fillMaxWidth().padding(16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilledTonalButton(onClick = { picking = 0 }, modifier = Modifier.weight(1f)) { Text(stringResource(R.string.links_add_out), maxLines = 1) }
                        FilledTonalButton(onClick = { picking = 1 }, modifier = Modifier.weight(1f)) { Text(stringResource(R.string.links_add_in), maxLines = 1) }
                    }
                } else {
                    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilterChip(tab == 0, onClick = { tab = 0 }, label = { Text(stringResource(R.string.links_out, outNodes.size)) })
                        FilterChip(tab == 1, onClick = { tab = 1 }, label = { Text(stringResource(R.string.links_in, inNodes.size)) })
                    }
                    val list = if (tab == 0) outNodes else inNodes
                    LazyColumn(Modifier.weight(1f).fillMaxWidth().padding(horizontal = 8.dp)) {
                        if (list.isEmpty()) {
                            item {
                                Text(
                                    stringResource(if (tab == 0) R.string.links_none_out else R.string.links_none_in),
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.padding(16.dp),
                                )
                            }
                        }
                        items(list, key = { it.id }) { n ->
                            NodeRow(n, onClick = { onOpen(n) }) {
                                IconButton(onClick = { if (tab == 0) onRemoveOut(n.id) else onRemoveIn(n.id) }) {
                                    Icon(Icons.Filled.Close, stringResource(R.string.remove_link), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                            }
                        }
                    }
                    FilledTonalButton(onClick = { picking = tab }, modifier = Modifier.fillMaxWidth().padding(16.dp)) {
                        Icon(Icons.Filled.Add, null, Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text(stringResource(if (tab == 0) R.string.links_add_out else R.string.links_add_in))
                    }
                }
            }
        }
        picking?.let { way ->
            val taken = if (way == 0) outgoing.toSet() else incoming.toSet()
            LinkPickerDialog(
                // A folder can link here (it keeps links), but only entries and folders other than this one.
                nodes.filter { it.id != me.id && it.id !in taken },
                title = if (way == 0) R.string.links_add_out else R.string.links_add_in,
                onPick = { n -> picking = null; if (way == 0) onAddOut(n) else onAddIn(n) },
                onDismiss = { picking = null },
            )
        }
    }
}

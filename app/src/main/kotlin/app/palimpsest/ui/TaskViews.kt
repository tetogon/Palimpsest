package app.palimpsest.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.DateRange
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.palimpsest.AppSettings
import app.palimpsest.R
import app.palimpsest.ffi.EntrySummary
import java.time.LocalDate
import java.time.YearMonth
import java.time.format.DateTimeFormatter
import java.util.Locale

/** The board's columns; a to-do is in one by its `done` and `doing` flags. */
enum class TaskColumn(val label: Int) {
    TODO(R.string.board_todo),
    DOING(R.string.board_doing),
    DONE(R.string.board_done);

    companion object {
        fun of(e: EntrySummary) = when {
            e.done -> DONE
            e.doing -> DOING
            else -> TODO
        }
    }
}

/** Drop targets of the board are named this, then the column. */
const val COLUMN_TARGET = "column:"

/** "3/5" and a thin bar: the task boxes in a to-do's text. */
@Composable
internal fun TaskProgress(done: UInt, total: UInt, modifier: Modifier = Modifier) {
    if (total == 0u) return
    val complete = done == total
    val color = if (complete) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.primary
    Row(modifier, verticalAlignment = Alignment.CenterVertically) {
        LinearProgressIndicator(
            progress = { done.toFloat() / total.toFloat() },
            modifier = Modifier.width(48.dp).height(4.dp).clip(RoundedCornerShape(2.dp)),
            color = color,
            trackColor = MaterialTheme.colorScheme.surfaceContainerHighest,
            drawStopIndicator = {},
        )
        Spacer(Modifier.width(6.dp))
        Text("$done/$total", style = MaterialTheme.typography.labelMedium, color = color)
    }
}

/** Small marks of an entry: read only, burning. */
@Composable
internal fun EntryFlags(e: EntrySummary, modifier: Modifier = Modifier) {
    if (!e.readOnly && e.burnAtMs == null && !e.burnOnRead) return
    val tint = MaterialTheme.colorScheme.onSurfaceVariant
    Row(modifier, horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
        if (e.readOnly) Icon(Icons.Filled.Lock, stringResource(R.string.read_only), Modifier.size(14.dp), tint = tint)
        if (e.burnAtMs != null || e.burnOnRead) Icon(FlameIcon, stringResource(R.string.burn), Modifier.size(14.dp), tint = MaterialTheme.colorScheme.error)
    }
}

/** List, today, calendar or board: how the to-do section shows its tasks. */
@Composable
internal fun TodoViewChips(current: AppSettings.TodoView, onPick: (AppSettings.TodoView) -> Unit) {
    val views = listOf(
        Triple(AppSettings.TodoView.LIST, R.string.todo_view_list, Icons.AutoMirrored.Filled.List),
        Triple(AppSettings.TodoView.TODAY, R.string.todo_view_today, TodayIcon),
        Triple(AppSettings.TodoView.CALENDAR, R.string.todo_view_calendar, Icons.Filled.DateRange),
        Triple(AppSettings.TodoView.BOARD, R.string.todo_view_board, BoardIcon),
    )
    Row(
        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        for ((view, label, icon) in views) Chip(stringResource(label), current == view, icon = icon, onClick = { onPick(view) })
    }
}

@Composable
private fun SectionHeader(text: String, color: Color = MaterialTheme.colorScheme.onSurfaceVariant) {
    Text(
        text,
        style = MaterialTheme.typography.titleSmall,
        color = color,
        modifier = Modifier.padding(start = 16.dp, top = 16.dp, bottom = 4.dp),
    )
}

/** What needs doing today: overdue, due today, in progress; then what was done today. */
@Composable
internal fun TodayTasks(items: List<EntrySummary>, picker: Picker, onSetDone: (String, Boolean) -> Unit) {
    val today = today()
    val open = items.filter { !it.done }
    val overdue = open.filter { e -> e.dueDate?.let { it < today } == true }.sortedBy { it.dueDate }
    val dueToday = open.filter { it.dueDate == today }
    val doing = open.filter { it.doing && it !in overdue && it !in dueToday }
    // Done today: ticked off today, by the time of its last change (ticking off is one); the
    // app keeps no separate time of completion.
    val zone = java.time.ZoneId.systemDefault()
    val doneToday = items.filter { it.done && java.time.Instant.ofEpochMilli(it.updatedMs).atZone(zone).toLocalDate().toEpochDay().toInt() == today }
    if (overdue.isEmpty() && dueToday.isEmpty() && doing.isEmpty() && doneToday.isEmpty()) {
        Column(Modifier.fillMaxSize()) {
            Box(Modifier.fillMaxWidth().height(320.dp)) { EmptyState(Icons.Filled.CheckCircle, R.string.today_empty, R.string.today_empty_hint) }
        }
        return
    }
    LazyColumn(contentPadding = PaddingValues(start = 8.dp, end = 8.dp, top = 4.dp, bottom = 96.dp)) {
        fun group(key: String, title: Int, list: List<EntrySummary>, color: @Composable () -> Color) {
            if (list.isEmpty()) return
            item(key = "h-$key") { SectionHeader("${stringResource(title)}  ${list.size}", color()) }
            items(list, key = { "$key-${it.entryId}" }) { e -> TodoRow(e, picker, onSetDone) }
        }
        group("overdue", R.string.today_overdue, overdue) { MaterialTheme.colorScheme.error }
        group("today", R.string.today_due, dueToday) { MaterialTheme.colorScheme.primary }
        group("doing", R.string.board_doing, doing) { MaterialTheme.colorScheme.onSurfaceVariant }
        group("done", R.string.today_done, doneToday) { MaterialTheme.colorScheme.onSurfaceVariant }
    }
}

/** Whether to-do [e] falls on [d]: its due date, or a later day of its series while open. */
private fun falls(e: EntrySummary, d: Int): Boolean {
    val due = e.dueDate ?: return false
    if (due == d) return true
    val r = e.repeat ?: return false
    return !e.done && occurs(r, due, d)
}

/** The month with the days that have to-dos marked; the chosen day's to-dos below. */
@Composable
internal fun TaskCalendar(
    items: List<EntrySummary>,
    picker: Picker,
    day: LocalDate,
    onDay: (LocalDate) -> Unit,
    onSetDone: (String, Boolean) -> Unit,
    onAdd: (LocalDate) -> Unit,
) {
    var month by remember { mutableStateOf(YearMonth.from(day)) }
    val locale = Locale.getDefault()
    val marked = remember(items, month) {
        (1..month.lengthOfMonth()).map { month.atDay(it) }
            .filter { date -> items.any { falls(it, date.toEpochDay().toInt()) } }.toSet()
    }
    val chosen = items.filter { falls(it, day.toEpochDay().toInt()) }.sortedBy { it.done }
    LazyColumn(contentPadding = PaddingValues(start = 8.dp, end = 8.dp, bottom = 96.dp)) {
        item(key = "month") {
            Row(Modifier.fillMaxWidth().padding(vertical = 4.dp, horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = { month = month.minusMonths(1) }) {
                    Icon(Icons.AutoMirrored.Filled.KeyboardArrowLeft, stringResource(R.string.previous_month))
                }
                Text(
                    month.format(DateTimeFormatter.ofPattern("LLLL yyyy", locale)).capitalized(),
                    style = MaterialTheme.typography.titleMedium,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.weight(1f).clickable {
                        month = YearMonth.now()
                        onDay(LocalDate.now())
                    },
                )
                IconButton(onClick = { month = month.plusMonths(1) }) {
                    Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, stringResource(R.string.next_month))
                }
            }
        }
        item(key = "grid") { Box(Modifier.padding(horizontal = 8.dp)) { MonthGrid(month, marked, day, onDay, locale) } }
        item(key = "day") {
            Text(
                day.format(DateTimeFormatter.ofPattern("EEEE, d MMMM", locale)).capitalized(),
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.padding(start = 16.dp, top = 20.dp, bottom = 4.dp),
            )
        }
        if (chosen.isEmpty()) {
            item(key = "none") {
                Column(Modifier.fillMaxWidth().padding(vertical = 12.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(stringResource(R.string.no_tasks_that_day), color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Spacer(Modifier.height(10.dp))
                    OutlinedButton(onClick = { onAdd(day) }) {
                        Icon(Icons.Filled.Add, null, Modifier.size(18.dp))
                        Spacer(Modifier.size(6.dp))
                        Text(stringResource(R.string.task_that_day))
                    }
                }
            }
        }
        items(chosen, key = { it.entryId }) { e -> TodoRow(e, picker, onSetDone) }
    }
}

/**
 * Three columns side by side: to do, in progress, done. A card is held and dragged onto
 * another column; a tap opens it.
 */
@Composable
internal fun TaskBoard(items: List<EntrySummary>, picker: Picker, drag: DragMove, onDrop: (Carried, String) -> Unit) {
    val today = today()
    val colors = MaterialTheme.colorScheme
    Row(Modifier.fillMaxSize().padding(horizontal = 8.dp, vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        for (col in TaskColumn.entries) {
            val list = items.filter { TaskColumn.of(it) == col }.let { l ->
                when (col) {
                    TaskColumn.DONE -> l.sortedByDescending { it.updatedMs }
                    else -> l.sortedWith(compareBy<EntrySummary> { it.dueDate ?: Int.MAX_VALUE })
                }
            }
            val key = COLUMN_TARGET + col.name
            val hot = drag.hover == key
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = if (hot) colors.primaryContainer else colors.surfaceContainerLow,
                border = if (hot) BorderStroke(2.dp, colors.primary) else null,
                modifier = Modifier.weight(1f).fillMaxHeight().dropTarget(drag, key).dropLift(hot),
            ) {
                Column {
                    Row(Modifier.fillMaxWidth().padding(start = 10.dp, end = 10.dp, top = 10.dp, bottom = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            stringResource(col.label),
                            style = MaterialTheme.typography.labelLarge,
                            color = if (hot) colors.onPrimaryContainer else colors.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        Text("${list.size}", style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant)
                    }
                    LazyColumn(
                        contentPadding = PaddingValues(start = 6.dp, end = 6.dp, bottom = 96.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        items(list, key = { it.entryId }) { e -> BoardCard(e, picker, drag, onDrop, today) }
                    }
                }
            }
        }
    }
}

@Composable
private fun BoardCard(e: EntrySummary, picker: Picker, drag: DragMove, onDrop: (Carried, String) -> Unit, today: Int) {
    val picked = picker.isPicked(e.entryId)
    val carried = (drag.carried as? Carried.Notes)?.ids?.contains(e.entryId) == true
    val colors = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(12.dp)
    val title = e.title.ifBlank { stringResource(R.string.untitled) }
    Surface(
        shape = shape,
        color = if (picked) colors.primaryContainer else colors.surface,
        border = if (picked) BorderStroke(2.dp, colors.primary) else BorderStroke(1.dp, colors.outlineVariant),
        modifier = Modifier
            .fillMaxWidth()
            .graphicsLayer { alpha = if (carried) 0.4f else 1f }
            .clip(shape)
            .carryable(
                drag, e.entryId,
                onTap = { picker.tap(e.entryId) },
                onHold = { if (!picker.isPicked(e.entryId)) picker.select(e.entryId) },
                carry = { Carried.Notes((picker.selection + e.entryId).toList(), title) },
                onDrop = onDrop,
            ),
    ) {
        Column(Modifier.padding(horizontal = 10.dp, vertical = 8.dp)) {
            Text(
                title,
                style = MaterialTheme.typography.bodyMedium,
                textDecoration = if (e.done) TextDecoration.LineThrough else null,
                color = if (e.done) colors.outline else colors.onSurface,
                maxLines = 4,
                overflow = TextOverflow.Ellipsis,
            )
            TaskProgress(e.checksDone, e.checksTotal, Modifier.padding(top = 6.dp))
            val due = e.dueDate
            if (due != null && !e.done) {
                Text(
                    dueLabel(due, today),
                    style = MaterialTheme.typography.labelSmall,
                    color = if (overdue(due, e.done, today)) colors.error else colors.primary,
                    maxLines = 1,
                    modifier = Modifier.padding(top = 4.dp),
                )
            }
            EntryFlags(e, Modifier.padding(top = 4.dp))
        }
    }
}

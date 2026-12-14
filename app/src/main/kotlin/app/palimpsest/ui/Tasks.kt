package app.palimpsest.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Check
import androidx.compose.material3.Button
import androidx.compose.material3.DatePicker
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberDatePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import app.palimpsest.R
import app.palimpsest.ffi.Repeat
import app.palimpsest.ffi.RepeatUnit
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.YearMonth
import java.time.temporal.WeekFields
import java.time.format.DateTimeFormatter
import java.time.format.TextStyle
import java.util.Locale

/** Today in the phone's calendar, as the core counts days. */
fun today(): Int = LocalDate.now().toEpochDay().toInt()

/** Monday to Friday. */
const val WORKDAYS: UByte = 0b0011111u

/** Day of week of a day number: 0 = Monday … 6 = Sunday. */
private fun weekday(day: Int) = LocalDate.ofEpochDay(day.toLong()).dayOfWeek.value - 1

/** The first day from [today] a new rule falls on: as the core does for a to-do without a date. */
fun firstDay(rule: Repeat, today: Int): Int = when {
    rule.unit == RepeatUnit.WEEK && rule.weekdays.toInt() != 0 ->
        (today until today + 7).firstOrNull { rule.weekdays.toInt() and (1 shl weekday(it)) != 0 } ?: today
    else -> today
}

/** Due before today, and the to-do still open. */
fun overdue(due: Int?, done: Boolean, today: Int) = due != null && !done && due < today

@Composable
fun dueLabel(day: Int, today: Int): String = when (day - today) {
    0 -> stringResource(R.string.due_today)
    1 -> stringResource(R.string.due_tomorrow)
    -1 -> stringResource(R.string.due_yesterday)
    else -> {
        val date = LocalDate.ofEpochDay(day.toLong())
        val pattern = if (date.year == LocalDate.ofEpochDay(today.toLong()).year) "EEE, d MMM" else "d MMM yyyy"
        date.format(DateTimeFormatter.ofPattern(pattern, Locale.getDefault()))
    }
}

@Composable
fun repeatLabel(r: Repeat): String {
    val n = r.every.toInt()
    val days = r.weekdays.toInt()
    return when (r.unit) {
        RepeatUnit.DAY -> if (n == 1) stringResource(R.string.repeat_every_day) else pluralStringResource(R.plurals.repeat_days, n, n)
        RepeatUnit.WEEK -> {
            if (n == 1 && r.weekdays == WORKDAYS) return stringResource(R.string.repeat_workdays)
            val base = if (n == 1) stringResource(R.string.repeat_every_week) else pluralStringResource(R.plurals.repeat_weeks, n, n)
            val names = (0..6).filter { days and (1 shl it) != 0 }
                .joinToString(", ") { DayOfWeek.of(it + 1).getDisplayName(TextStyle.SHORT, Locale.getDefault()) }
            if (Integer.bitCount(days) > 1) "$base: $names" else base
        }
        RepeatUnit.MONTH -> if (n == 1) stringResource(R.string.repeat_every_month) else pluralStringResource(R.plurals.repeat_months, n, n)
        RepeatUnit.YEAR -> if (n == 1) stringResource(R.string.repeat_every_year) else pluralStringResource(R.plurals.repeat_years, n, n)
    }
}

/** The due date and the repeat rule of a to-do, as two chips under its title. */
@Composable
fun TaskSchedule(due: Int?, repeat: Repeat?, done: Boolean, onDue: () -> Unit, onRepeat: () -> Unit) {
    val today = today()
    Row(
        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(bottom = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        FilterChip(
            selected = due != null,
            onClick = onDue,
            label = {
                Text(
                    if (due != null) dueLabel(due, today) else stringResource(R.string.due_date),
                    color = if (overdue(due, done, today)) MaterialTheme.colorScheme.error else Color.Unspecified,
                )
            },
            leadingIcon = { Icon(EventIcon, null, Modifier.width(18.dp)) },
        )
        FilterChip(
            selected = repeat != null,
            onClick = onRepeat,
            label = { Text(if (repeat != null) repeatLabel(repeat) else stringResource(R.string.repeat)) },
            leadingIcon = { Icon(RepeatIcon, null, Modifier.width(18.dp)) },
        )
    }
}

/** A date picker that can also take the date away. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DueDialog(current: Int?, onPick: (Int?) -> Unit, onDismiss: () -> Unit) {
    val state = rememberDatePickerState(initialSelectedDateMillis = (current ?: today()).toLong() * 86_400_000L)
    DatePickerDialog(
        onDismissRequest = onDismiss,
        confirmButton = {
            TextButton(onClick = { state.selectedDateMillis?.let { onPick((it / 86_400_000L).toInt()) } ?: onDismiss() }) {
                Text(stringResource(R.string.save))
            }
        },
        dismissButton = {
            Row {
                if (current != null) TextButton(onClick = { onPick(null) }) { Text(stringResource(R.string.due_remove)) }
                TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) }
            }
        },
    ) { DatePicker(state, title = { Text(stringResource(R.string.due_date), Modifier.padding(start = 24.dp, top = 16.dp)) }) }
}

private enum class Preset(val label: Int) {
    NEVER(R.string.repeat_never),
    DAILY(R.string.repeat_every_day),
    WORKDAYS(R.string.repeat_workdays),
    WEEKLY(R.string.repeat_every_week),
    MONTHLY(R.string.repeat_every_month),
    YEARLY(R.string.repeat_every_year),
    CUSTOM(R.string.repeat_custom),
}

private fun presetOf(r: Repeat?): Preset = when {
    r == null -> Preset.NEVER
    r.every.toInt() != 1 -> Preset.CUSTOM
    r.unit == RepeatUnit.DAY -> Preset.DAILY
    r.unit == RepeatUnit.WEEK && r.weekdays == WORKDAYS -> Preset.WORKDAYS
    r.unit == RepeatUnit.WEEK && Integer.bitCount(r.weekdays.toInt()) <= 1 -> Preset.WEEKLY
    r.unit == RepeatUnit.MONTH -> Preset.MONTHLY
    r.unit == RepeatUnit.YEAR -> Preset.YEARLY
    else -> Preset.CUSTOM
}

/** Monday-based week number, as the core counts weeks. */
private fun week(d: Int) = Math.floorDiv(d + 3, 7)

/** The rule with what it leaves open taken from [due], as the core stores it (Repeat::anchored). */
fun anchored(r: Repeat, due: Int): Repeat {
    val date = LocalDate.ofEpochDay(due.toLong())
    return Repeat(
        r.unit,
        r.every.coerceIn(1u, 999u),
        if (r.unit == RepeatUnit.WEEK && r.weekdays.toInt() == 0) (1 shl weekday(due)).toUByte() else r.weekdays,
        if ((r.unit == RepeatUnit.MONTH || r.unit == RepeatUnit.YEAR) && r.day.toInt() == 0) date.dayOfMonth.toUByte() else r.day,
    )
}

/** Whether a to-do due on [due] with rule [r] comes again on [d] (the core's Repeat::occurs). */
fun occurs(r: Repeat, due: Int, d: Int): Boolean {
    if (d < due) return false
    val a = anchored(r, due)
    val every = a.every.toInt()
    return when (a.unit) {
        RepeatUnit.DAY -> (d - due) % every == 0
        RepeatUnit.WEEK -> (week(d) - week(due)) % every == 0 && a.weekdays.toInt() and (1 shl weekday(d)) != 0
        RepeatUnit.MONTH, RepeatUnit.YEAR -> {
            val from = LocalDate.ofEpochDay(due.toLong())
            val on = LocalDate.ofEpochDay(d.toLong())
            val months = (on.year - from.year) * 12 + on.monthValue - from.monthValue
            val step = if (a.unit == RepeatUnit.YEAR) 12 * every else every
            months % step == 0 && on.dayOfMonth == a.day.toInt().coerceIn(1, on.lengthOfMonth())
        }
    }
}

/** The first [n] days from [due] on which the to-do falls. */
private fun upcoming(r: Repeat, due: Int, n: Int): List<Int> {
    val out = mutableListOf<Int>()
    var d = due
    while (out.size < n && d - due < 40_000) {
        if (occurs(r, due, d)) out += d
        d++
    }
    return out
}

/**
 * How a to-do repeats: the usual choices as chips, or every N days, weeks (on the chosen
 * weekdays), months or years. Below, the month calendar marks every day it falls on; a tap
 * on a day starts the series there. Gives the rule and the day it starts.
 */
@OptIn(ExperimentalLayoutApi::class, ExperimentalMaterial3Api::class)
@Composable
fun RepeatDialog(current: Repeat?, due: Int?, onPick: (Repeat?, Int?) -> Unit, onDismiss: () -> Unit) {
    val today = today()
    var preset by remember { mutableStateOf(presetOf(current)) }
    var unit by remember { mutableStateOf(current?.unit ?: RepeatUnit.WEEK) }
    var every by remember { mutableIntStateOf((current?.every ?: 1u).toInt()) }
    var start by remember { mutableIntStateOf(due ?: today) }
    var weekdays by remember {
        mutableIntStateOf(current?.weekdays?.toInt()?.takeIf { it != 0 } ?: (1 shl weekday(due ?: today)))
    }
    var month by remember { mutableStateOf(YearMonth.from(LocalDate.ofEpochDay(start.toLong()))) }
    fun rule(): Repeat? = when (preset) {
        Preset.NEVER -> null
        Preset.DAILY -> Repeat(RepeatUnit.DAY, 1u, 0u, 0u)
        Preset.WORKDAYS -> Repeat(RepeatUnit.WEEK, 1u, WORKDAYS, 0u)
        Preset.WEEKLY -> Repeat(RepeatUnit.WEEK, 1u, 0u, 0u)
        Preset.MONTHLY -> Repeat(RepeatUnit.MONTH, 1u, 0u, 0u)
        Preset.YEARLY -> Repeat(RepeatUnit.YEAR, 1u, 0u, 0u)
        Preset.CUSTOM -> Repeat(unit, every.coerceIn(1, 999).toUInt(), if (unit == RepeatUnit.WEEK) weekdays.toUByte() else 0u, 0u)
    }
    val r = rule()
    // The series starts on its first day from the chosen one (by the weekdays, if any).
    val first = r?.let { rr -> (start until start + 7 * 999).firstOrNull { occurs(rr, start, it) } } ?: start
    val next = r?.let { upcoming(it, first, 4) }.orEmpty()
    val locale = Locale.getDefault()
    val colors = MaterialTheme.colorScheme

    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(
            shape = RoundedCornerShape(28.dp),
            color = colors.surfaceContainerHigh,
            modifier = Modifier.fillMaxWidth(0.94f).widthIn(max = 520.dp),
        ) {
            Column(Modifier.verticalScroll(rememberScrollState()).padding(vertical = 20.dp)) {
                // Heading: what the rule says, as it changes.
                Row(Modifier.padding(horizontal = 24.dp), verticalAlignment = Alignment.CenterVertically) {
                    Surface(shape = CircleShape, color = colors.primaryContainer, contentColor = colors.onPrimaryContainer) {
                        Icon(RepeatIcon, null, Modifier.padding(10.dp).size(24.dp))
                    }
                    Spacer(Modifier.width(14.dp))
                    Column {
                        Text(stringResource(R.string.repeat), style = MaterialTheme.typography.titleLarge)
                        Text(
                            if (r != null) repeatLabel(anchored(r, first)) else stringResource(R.string.repeat_never),
                            style = MaterialTheme.typography.bodyMedium,
                            color = if (r != null) colors.primary else colors.onSurfaceVariant,
                        )
                    }
                }
                Spacer(Modifier.height(18.dp))
                FlowRow(
                    Modifier.padding(horizontal = 20.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    for (p in Preset.entries) {
                        FilterChip(
                            selected = preset == p,
                            onClick = { preset = p },
                            label = { Text(stringResource(p.label)) },
                            leadingIcon = if (preset == p) {
                                { Icon(Icons.Filled.Check, null, Modifier.size(18.dp)) }
                            } else null,
                        )
                    }
                }

                if (preset == Preset.CUSTOM) {
                    Surface(
                        shape = RoundedCornerShape(20.dp),
                        color = colors.surfaceContainerLowest,
                        modifier = Modifier.padding(horizontal = 20.dp, vertical = 12.dp).fillMaxWidth(),
                    ) {
                        Column(Modifier.padding(16.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(stringResource(R.string.repeat_every), style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                                FilledTonalIconButton(onClick = { every = (every - 1).coerceAtLeast(1) }, enabled = every > 1) {
                                    Text("−", style = MaterialTheme.typography.titleLarge)
                                }
                                Text(
                                    "$every",
                                    style = MaterialTheme.typography.headlineSmall,
                                    textAlign = TextAlign.Center,
                                    modifier = Modifier.widthIn(min = 48.dp),
                                )
                                FilledTonalIconButton(onClick = { every = (every + 1).coerceAtMost(999) }) {
                                    Icon(Icons.Filled.Add, null)
                                }
                            }
                            Spacer(Modifier.height(12.dp))
                            val units = listOf(
                                RepeatUnit.DAY to R.string.unit_days,
                                RepeatUnit.WEEK to R.string.unit_weeks,
                                RepeatUnit.MONTH to R.string.unit_months,
                                RepeatUnit.YEAR to R.string.unit_years,
                            )
                            SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                                units.forEachIndexed { i, (u, label) ->
                                    SegmentedButton(
                                        selected = unit == u,
                                        onClick = { unit = u },
                                        shape = SegmentedButtonDefaults.itemShape(i, units.size),
                                        label = { Text(stringResource(label), maxLines = 1) },
                                    )
                                }
                            }
                            if (unit == RepeatUnit.WEEK) {
                                Spacer(Modifier.height(14.dp))
                                val firstDay = WeekFields.of(locale).firstDayOfWeek
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    for (i in 0 until 7) {
                                        val day = firstDay.plus(i.toLong())
                                        val bit = 1 shl (day.value - 1)
                                        val on = weekdays and bit != 0
                                        Surface(
                                            shape = CircleShape,
                                            color = if (on) colors.primary else Color.Transparent,
                                            contentColor = if (on) colors.onPrimary else colors.onSurface,
                                            border = if (on) null else BorderStroke(1.dp, colors.outlineVariant),
                                            modifier = Modifier.weight(1f).aspectRatio(1f).clip(CircleShape).clickable {
                                                // At least one day stays ticked.
                                                weekdays = (weekdays xor bit).takeIf { it != 0 } ?: weekdays
                                            },
                                        ) {
                                            Box(contentAlignment = Alignment.Center) {
                                                Text(day.getDisplayName(TextStyle.SHORT_STANDALONE, locale).take(2), style = MaterialTheme.typography.labelLarge)
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                if (r != null) {
                    Spacer(Modifier.height(8.dp))
                    Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                        IconButton(onClick = { month = month.minusMonths(1) }) {
                            Icon(Icons.AutoMirrored.Filled.KeyboardArrowLeft, stringResource(R.string.previous_month))
                        }
                        Text(
                            month.format(DateTimeFormatter.ofPattern("LLLL yyyy", locale)).replaceFirstChar { it.titlecase(locale) },
                            style = MaterialTheme.typography.titleMedium,
                            textAlign = TextAlign.Center,
                            modifier = Modifier.weight(1f),
                        )
                        IconButton(onClick = { month = month.plusMonths(1) }) {
                            Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, stringResource(R.string.next_month))
                        }
                    }
                    val marked = remember(r, first, month) {
                        (1..month.lengthOfMonth()).map { month.atDay(it) }
                            .filter { occurs(r, first, it.toEpochDay().toInt()) }.toSet()
                    }
                    Box(Modifier.padding(horizontal = 16.dp)) {
                        MonthGrid(month, marked, LocalDate.ofEpochDay(first.toLong()), { start = it.toEpochDay().toInt() }, locale)
                    }
                    Text(
                        stringResource(R.string.repeat_tap_day),
                        style = MaterialTheme.typography.labelMedium,
                        color = colors.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 24.dp, vertical = 4.dp),
                    )
                    if (next.isNotEmpty()) {
                        Row(
                            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 20.dp, vertical = 8.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            next.forEachIndexed { i, d ->
                                Surface(
                                    shape = RoundedCornerShape(12.dp),
                                    color = if (i == 0) colors.primaryContainer else colors.surfaceContainerHighest,
                                    contentColor = if (i == 0) colors.onPrimaryContainer else colors.onSurfaceVariant,
                                ) {
                                    Text(dueLabel(d, today), style = MaterialTheme.typography.labelLarge, modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp))
                                }
                            }
                        }
                    }
                } else {
                    Text(
                        stringResource(R.string.repeat_hint),
                        style = MaterialTheme.typography.bodyMedium,
                        color = colors.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 24.dp, vertical = 16.dp),
                    )
                }

                Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 8.dp), horizontalArrangement = Arrangement.End) {
                    TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) }
                    Spacer(Modifier.width(8.dp))
                    Button(onClick = { onPick(r, if (r != null) first else due) }) { Text(stringResource(R.string.done)) }
                }
            }
        }
    }
}

/** Forgets what [r] took from the old due date [old] (one weekday, the day of the month), so it follows a new one. */
fun reanchor(r: Repeat, old: Int?): Repeat {
    if (old == null) return r
    val a = anchored(Repeat(r.unit, r.every, 0u, 0u), old)
    return Repeat(
        r.unit, r.every,
        if (r.weekdays == a.weekdays) 0u else r.weekdays,
        if (r.day == a.day) 0u else r.day,
    )
}

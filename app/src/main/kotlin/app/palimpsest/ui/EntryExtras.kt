package app.palimpsest.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DatePicker
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberDatePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.palimpsest.R
import app.palimpsest.ffi.Revision
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle

/** Date and time of [ms] in the phone's zone, as the locale writes them. */
internal fun dateTime(ms: Long): String =
    Instant.ofEpochMilli(ms).atZone(ZoneId.systemDefault()).format(DateTimeFormatter.ofLocalizedDateTime(FormatStyle.MEDIUM, FormatStyle.SHORT))

/** Above the text: the entry burnt as it opened, or when it will burn, or that it is read only. */
@Composable
internal fun EntryBanner(draft: Draft) {
    val colors = MaterialTheme.colorScheme
    val (text, warn) = when {
        draft.burnt -> stringResource(R.string.burnt_on_open) to true
        draft.burnAtMs != null && draft.burnOnRead -> stringResource(R.string.burns_at_or_read, dateTime(draft.burnAtMs)) to true
        draft.burnAtMs != null -> stringResource(R.string.burns_at, dateTime(draft.burnAtMs)) to true
        draft.burnOnRead -> stringResource(R.string.burns_on_read) to true
        draft.readOnly -> stringResource(R.string.read_only_banner) to false
        else -> return
    }
    Surface(
        color = if (warn) colors.errorContainer else colors.surfaceContainerHigh,
        contentColor = if (warn) colors.onErrorContainer else colors.onSurfaceVariant,
        shape = RoundedCornerShape(12.dp),
        modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp),
    ) {
        Row(Modifier.padding(horizontal = 12.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(if (warn) FlameIcon else Icons.Filled.Lock, null, Modifier.size(18.dp))
            Spacer(Modifier.width(10.dp))
            Text(text, style = MaterialTheme.typography.bodyMedium)
        }
    }
}

private enum class BurnChoice(val label: Int, val hours: Long?) {
    NEVER(R.string.burn_never, null),
    HOUR(R.string.burn_hour, 1),
    DAY(R.string.burn_day, 24),
    WEEK(R.string.burn_week, 24 * 7),
    DATE(R.string.burn_date, null),
}

/**
 * When the entry burns: never, after a while, at the end of a chosen day; and, apart from
 * that, when it is next opened. Burning deletes it for good and erases its blocks.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun BurnDialog(atMs: Long?, onRead: Boolean, onPick: (Long?, Boolean) -> Unit, onDismiss: () -> Unit) {
    var choice by remember { mutableStateOf(if (atMs == null) BurnChoice.NEVER else BurnChoice.DATE) }
    var day by remember { mutableStateOf<LocalDate?>(atMs?.let { Instant.ofEpochMilli(it).atZone(ZoneId.systemDefault()).toLocalDate() }) }
    var keepAt by remember { mutableStateOf(atMs) }
    var read by remember { mutableStateOf(onRead) }
    var picking by remember { mutableStateOf(false) }
    fun at(): Long? = when (choice) {
        BurnChoice.NEVER -> null
        BurnChoice.DATE -> keepAt ?: day?.plusDays(1)?.atStartOfDay(ZoneId.systemDefault())?.toInstant()?.toEpochMilli()
        else -> System.currentTimeMillis() + choice.hours!! * 3_600_000L
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        icon = { Icon(FlameIcon, null, tint = MaterialTheme.colorScheme.error) },
        title = { Text(stringResource(R.string.burn)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text(stringResource(R.string.burn_hint), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Spacer(Modifier.size(8.dp))
                for (c in BurnChoice.entries) {
                    Row(
                        Modifier.fillMaxWidth().selectable(choice == c, role = Role.RadioButton) {
                            choice = c
                            keepAt = null
                            if (c == BurnChoice.DATE) picking = true
                        }.padding(vertical = 2.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        RadioButton(selected = choice == c, onClick = null)
                        Spacer(Modifier.width(8.dp))
                        val label = stringResource(c.label)
                        val shown = if (c == BurnChoice.DATE && choice == c) at()?.let { "$label: ${dateTime(it)}" } ?: label else label
                        Text(shown, style = MaterialTheme.typography.bodyLarge)
                    }
                }
                HorizontalDivider(Modifier.padding(vertical = 8.dp))
                Row(
                    Modifier.fillMaxWidth().clickable { read = !read }.padding(vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(stringResource(R.string.burn_on_read), style = MaterialTheme.typography.bodyLarge)
                        Text(stringResource(R.string.burn_on_read_hint), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Spacer(Modifier.width(8.dp))
                    Switch(checked = read, onCheckedChange = { read = it })
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = { onPick(at(), read) },
                enabled = choice != BurnChoice.DATE || at() != null,
            ) { Text(stringResource(R.string.save)) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } },
    )
    if (picking) {
        val state = rememberDatePickerState(
            initialSelectedDateMillis = (day ?: LocalDate.now().plusDays(1)).toEpochDay() * 86_400_000L,
            selectableDates = object : androidx.compose.material3.SelectableDates {
                override fun isSelectableDate(utcTimeMillis: Long) = utcTimeMillis / 86_400_000L >= LocalDate.now().toEpochDay()
            },
        )
        DatePickerDialog(
            onDismissRequest = { picking = false },
            confirmButton = {
                TextButton(onClick = {
                    state.selectedDateMillis?.let { day = LocalDate.ofEpochDay(it / 86_400_000L); keepAt = null }
                    picking = false
                }) { Text(stringResource(R.string.save)) }
            },
            dismissButton = { TextButton(onClick = { picking = false }) { Text(stringResource(R.string.cancel)) } },
        ) { DatePicker(state, title = { Text(stringResource(R.string.burn_date_title), Modifier.padding(start = 24.dp, top = 16.dp)) }) }
    }
}

/** Earlier versions of the text, newest first; one opens to read and to bring back. */
@Composable
/** [onRestore]: null while the entry is protected from editing (versions can be read, not brought back). */
internal fun HistoryDialog(list: List<Revision>, purgeManual: Boolean, onRestore: ((Revision) -> Unit)?, onDismiss: () -> Unit) {
    var open by remember { mutableStateOf<Revision?>(null) }
    val shown = open
    if (shown != null) {
        AlertDialog(
            onDismissRequest = { open = null },
            title = { Text(dateTime(shown.updatedMs)) },
            text = {
                Column(Modifier.heightIn(max = 480.dp).verticalScroll(rememberScrollState())) {
                    if (shown.title.isNotBlank()) {
                        Text(shown.title, style = MaterialTheme.typography.titleMedium)
                        Spacer(Modifier.size(8.dp))
                    }
                    Text(shown.body.ifBlank { stringResource(R.string.md_empty) }, style = MaterialTheme.typography.bodyMedium)
                }
            },
            confirmButton = {
                if (onRestore != null) TextButton(onClick = { onRestore(shown); open = null }) { Text(stringResource(R.string.history_restore)) }
                else TextButton(onClick = { open = null }) { Text(stringResource(R.string.back)) }
            },
            dismissButton = { if (onRestore != null) TextButton(onClick = { open = null }) { Text(stringResource(R.string.back)) } },
        )
        return
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        icon = { Icon(RestoreIcon, null) },
        title = { Text(stringResource(R.string.history)) },
        text = {
            if (list.isEmpty()) {
                Text(
                    stringResource(if (purgeManual) R.string.history_empty_manual else R.string.history_empty_immediate),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                LazyColumn(Modifier.heightIn(max = 480.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    item {
                        Text(
                            stringResource(R.string.history_hint),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(bottom = 8.dp),
                        )
                    }
                    items(list, key = { it.revisionId }) { r ->
                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = MaterialTheme.colorScheme.surfaceContainerHigh,
                            modifier = Modifier.fillMaxWidth().clickable { open = r },
                        ) {
                            Column(Modifier.padding(12.dp)) {
                                Text(dateTime(r.updatedMs), style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
                                val text = listOf(r.title, r.body).filter { it.isNotBlank() }.joinToString("\n")
                                Text(
                                    text.ifBlank { stringResource(R.string.md_empty) },
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = if (text.isBlank()) MaterialTheme.colorScheme.outline else Color.Unspecified,
                                    maxLines = 3,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.close)) } },
    )
}

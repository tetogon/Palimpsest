package app.palimpsest.ui

import androidx.annotation.StringRes
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import app.palimpsest.R

/** What the insert menu ("/" in the text, or + in the bar) offers. [keys]: English words that find it too. */
enum class InsertItem(@StringRes val label: Int, val keys: String, val icon: ImageVector? = null, val glyph: String? = null) {
    H1(R.string.slash_h1, "h1 heading title", glyph = "H1"),
    H2(R.string.slash_h2, "h2 heading subtitle", glyph = "H2"),
    H3(R.string.slash_h3, "h3 heading", glyph = "H3"),
    BULLETS(R.string.md_bullets, "bullet list ul", BulletListIcon),
    NUMBERS(R.string.md_numbers, "numbered list ol", NumberedListIcon),
    TASKS(R.string.md_tasks, "todo task checkbox check", CheckBoxIcon),
    TOGGLE(R.string.slash_toggle, "toggle details collapse fold spoiler", ToggleOpenIcon),
    QUOTE(R.string.md_quote, "quote blockquote citation", QuoteIcon),
    TABLE(R.string.md_table, "table grid", glyph = "▦"),
    CODE(R.string.slash_code, "code fence snippet", CodeIcon),
    FORMULA(R.string.slash_formula, "math formula latex equation", glyph = "∑"),
    DIVIDER(R.string.slash_divider, "divider hr line rule separator", DividerIcon),
    NOTE_LINK(R.string.note_link, "link note page mention entry", NoteLinkIcon),
    WEB_LINK(R.string.md_link, "link url web", LinkIcon),
    DATE(R.string.slash_date, "date today", EventIcon),
    PHOTO(R.string.attach_gallery, "photo image picture gallery", ImageIcon),
    CAMERA(R.string.attach_camera, "camera photo", CameraIcon),
    VIDEO(R.string.attach_video, "video movie clip", VideoIcon),
    FILE(R.string.attach_file, "file document pdf attach", FileIcon),
    VOICE(R.string.attach_voice, "voice audio record mic", MicIcon),
    ;

    fun matches(label: String, query: String): Boolean {
        val q = query.trim().lowercase()
        if (q.isEmpty()) return true
        return label.lowercase().split(' ').any { it.startsWith(q) } || label.lowercase().startsWith(q) ||
            keys.split(' ').any { it.startsWith(q) }
    }
}

/**
 * The insert menu, docked above the formatting bar like Notion's on a phone. Hidden while
 * nothing matches what was typed after "/".
 */
@Composable
fun InsertMenu(query: String, onPick: (InsertItem) -> Unit, onClose: () -> Unit, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val items = remember(query) { InsertItem.entries.filter { it.matches(context.getString(it.label), query) } }
    if (items.isEmpty()) return
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        shape = RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp),
        modifier = modifier.fillMaxWidth(),
    ) {
        Column {
            Row(Modifier.padding(start = 20.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    if (query.isEmpty()) stringResource(R.string.insert) else "/$query",
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.weight(1f),
                )
                IconButton(onClick = onClose) { Icon(Icons.Filled.Close, stringResource(R.string.close), Modifier.size(20.dp)) }
            }
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            LazyColumn(Modifier.heightIn(max = 248.dp)) {
                items(items, key = { it.name }) { item ->
                    Row(
                        Modifier.fillMaxWidth().clickable { onPick(item) }.padding(horizontal = 16.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Surface(shape = RoundedCornerShape(8.dp), color = MaterialTheme.colorScheme.surfaceContainerHighest, modifier = Modifier.size(36.dp)) {
                            Box(contentAlignment = Alignment.Center) {
                                if (item.icon != null) {
                                    Icon(item.icon, null, Modifier.size(20.dp))
                                } else {
                                    Text(item.glyph.orEmpty(), fontFamily = FontFamily.Serif, fontWeight = FontWeight.Bold, style = MaterialTheme.typography.titleSmall)
                                }
                            }
                        }
                        Spacer(Modifier.width(14.dp))
                        Text(stringResource(item.label), style = MaterialTheme.typography.bodyLarge)
                    }
                }
            }
        }
    }
}

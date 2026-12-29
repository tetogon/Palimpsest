package app.palimpsest.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.palimpsest.R
import app.palimpsest.ui.ThemeCss.Part
import java.util.Locale

/** What can be picked in the theme editor. [part] null: the whole app. */
enum class ThemeElement(@StringRes val label: Int, val part: Part?) {
    APP(R.string.theme_el_app, null),
    NOTE(R.string.theme_el_note, Part.NOTE),
    TITLE(R.string.title, Part.TITLE),
    H1(R.string.theme_el_h1, Part.H1),
    H2(R.string.theme_el_h2, Part.H2),
    H3(R.string.theme_el_h3, Part.H3),
    LINK(R.string.theme_el_links, Part.LINK),
    STRONG(R.string.theme_el_strong, Part.STRONG),
    EM(R.string.theme_el_em, Part.EM),
    CODE(R.string.theme_el_code, Part.CODE),
    QUOTE(R.string.theme_el_quote, Part.QUOTE),
    CARD(R.string.theme_el_cards, Part.CARD),
    FOLDER(R.string.theme_el_folders, Part.FOLDER),
    TAG(R.string.tags, Part.TAG),
    BUTTON(R.string.theme_el_buttons, Part.BUTTON),
    INPUT(R.string.theme_el_fields, Part.INPUT),
}

private val COLOR_LABELS = listOf(
    "--background" to R.string.theme_c_background, "--text" to R.string.theme_c_text,
    "--accent" to R.string.theme_c_accent, "--surface" to R.string.theme_c_surface,
    "--surface-high" to R.string.theme_c_surface_high, "--border" to R.string.theme_c_border,
    "--muted" to R.string.theme_c_muted, "--second" to R.string.theme_c_second,
    "--accent-soft" to R.string.theme_c_accent_soft, "--accent-text" to R.string.theme_c_accent_text,
    "--error" to R.string.theme_c_error,
)

/** The name of a colour variable, for messages. */
@StringRes
fun themeColorLabel(name: String): Int? = COLOR_LABELS.firstOrNull { it.first == name }?.second

/** One colour of an element: what the theme sets, and what it is when the theme does not say. */
class ThemeColor(val name: String, @StringRes val label: Int, val value: Color?, val own: Color)

/**
 * Reads and changes one [element] of the theme [css] in the mode [dark]. Built anew with every
 * change of the text; [change] gets the new one.
 */
class ThemeHandle(val element: ThemeElement, val css: String, val dark: Boolean, val dressed: Dressed, fonts: List<ThemeCss.Font>, private val change: (String) -> Unit) {
    val part = element.part
    val style = part?.let { dressed.look[it] } ?: ThemeCss.Style()
    private val values = ThemeCss.values(ThemeCss.parse(css), dark, fonts)

    fun set(name: String, value: String) = change(ThemeEdit.set(css, dark, part, name, value))
    fun reset(vararg names: String) = change(names.fold(css) { text, name -> ThemeEdit.reset(text, dark, part, name) })

    fun has(property: String) = part != null && property in part.properties

    /** Whether the theme says anything about this element. */
    val touched get() = part != null && style != ThemeCss.Style()

    val fontName = if (part == null) ThemeCss.FONT else "font-family"
    val hasFont = part == null || has("font-family")
    val font = if (part == null) values.font else style.font

    /** Its own corners, null when unset. */
    val radius = if (part == null) values.radius else style.radius
    val radiusName = if (part == null) ThemeCss.RADIUS else "border-radius"

    val colors: List<ThemeColor> = dressed.scheme.let { c ->
        if (part == null) {
            val own = c.variables()
            return@let COLOR_LABELS.map { (name, label) -> ThemeColor(name, label, values.colors[name], own.getValue(name)) }
        }
        val inner = if (part == Part.TAG) c.onSurfaceVariant else c.onSurface
        listOfNotNull(
            if (has("color")) ThemeColor(
                "color", R.string.theme_c_text, style.color,
                when (part) {
                    Part.LINK -> c.primary
                    Part.QUOTE -> c.onSurfaceVariant
                    Part.BUTTON -> style.text(c.onPrimary) ?: c.onPrimary
                    else -> style.text(inner) ?: inner
                },
            ) else null,
            if (has("background")) ThemeColor(
                "background", R.string.theme_c_background, style.background,
                when (part) {
                    Part.NOTE, Part.CARD -> c.background
                    Part.FOLDER -> c.surfaceContainerLow
                    Part.BUTTON -> c.primary
                    Part.CODE -> c.surfaceContainerHighest
                    else -> c.surfaceContainerHigh
                },
            ) else null,
            if (has("border-color")) ThemeColor(
                "border-color", if (part == Part.QUOTE) R.string.theme_p_bar else R.string.theme_c_border, style.border,
                if (part == Part.QUOTE) c.primary else c.outlineVariant,
            ) else null,
        )
    }

    /** Colours at hand in the picker: the theme's own. */
    val near get() = dressed.scheme.let { listOf(it.background, it.onSurface, it.primary, it.tertiary, it.surfaceContainerHigh, it.onSurfaceVariant) }.distinct()
}

/** Everything about one element at a glance; [onColor] and [onFont] open their own pages. */
@Composable
fun ThemeControls(h: ThemeHandle, onColor: (String) -> Unit, onFont: () -> Unit) {
    val part = h.part
    val s = h.style
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 8.dp)) {
        for (c in h.colors) ColorDot(c) { onColor(c.name) }
    }
    Column(Modifier.padding(horizontal = 16.dp)) {
        if (h.has("font-size")) {
            val own = when (part) { Part.NOTE -> READING_SP; Part.H2 -> 24f; Part.H3 -> 22f; else -> 28f }
            SizeRow(R.string.theme_p_size, s.size, own, if (part == Part.NOTE) 12f..32f else 14f..44f) { h.set("font-size", px(it)) }
        }
        if (h.has("line-height")) {
            SizeRow(R.string.theme_p_line, s.line, 28f / 18f, 1f..2.4f, step = 0.1f) { h.set("line-height", String.format(Locale.ROOT, "%.1f", it)) }
        }
        if (h.has("border-width")) {
            val own = when (part) {
                Part.QUOTE -> 3f
                Part.CARD, Part.FOLDER -> 1f
                // A border colour alone gives them a border.
                else -> if (s.border != null) 1f else 0f
            }
            SizeRow(if (part == Part.QUOTE) R.string.theme_p_bar_width else R.string.theme_p_border_width, s.borderWidth, own, 0f..6f) { h.set("border-width", px(it)) }
        }
        if (part == null || h.has("border-radius")) {
            val own = if (part == null) 16f else (when (part) { Part.TAG -> 8f; Part.CODE -> 12f; else -> 16f }) * h.dressed.look.corners
            SizeRow(R.string.theme_p_radius, h.radius, own, 0f..32f) { h.set(h.radiusName, px(it)) }
        }
        if (h.hasFont) FontRow(h.font, onFont)
        Row(Modifier.padding(vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (h.has("font-weight")) {
                // The title is typed in bold but read in medium; the theme's word goes for both.
                val on = s.weight?.let { it >= 600 } ?: (part == Part.H3)
                Letter("B", R.string.theme_p_bold, on, TextStyle(fontWeight = FontWeight.Bold)) { h.set("font-weight", if (on) "normal" else "bold") }
            }
            if (h.has("font-style")) {
                val on = s.italic ?: (part == Part.QUOTE)
                Letter("I", R.string.theme_p_italic, on, TextStyle(fontStyle = FontStyle.Italic)) { h.set("font-style", if (on) "normal" else "italic") }
            }
            if (h.has("text-decoration")) {
                val on = s.underline ?: true
                Letter("U", R.string.theme_p_underline, on, TextStyle(textDecoration = TextDecoration.Underline)) { h.set("text-decoration", if (on) "none" else "underline") }
            }
        }
    }
}

private fun px(v: Float) = "${Math.round(v)}px"

// ---- Rows ---------------------------------------------------------------------------------------

@Composable
private fun ColorDot(c: ThemeColor, onClick: () -> Unit) {
    Column(
        Modifier.width(76.dp).clip(RoundedCornerShape(12.dp)).clickable(role = Role.Button, onClick = onClick).padding(vertical = 8.dp, horizontal = 2.dp),
        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Surface(shape = CircleShape, color = c.value ?: c.own, border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline), modifier = Modifier.size(44.dp)) {}
        Text(
            stringResource(c.label), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center, maxLines = 2, overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun SizeRow(@StringRes label: Int, value: Float?, own: Float, range: ClosedFloatingPointRange<Float>, step: Float = 1f, onSet: (Float) -> Unit) {
    val shown = value ?: own
    val name = stringResource(label)
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(name, Modifier.width(112.dp), style = MaterialTheme.typography.bodyMedium)
        Slider(
            shown.coerceIn(range.start, range.endInclusive),
            onValueChange = { v ->
                val to = Math.round(v / step) * step
                if (Math.abs(to - shown) > step / 2) onSet(to)
            },
            valueRange = range,
            modifier = Modifier.weight(1f).semantics { contentDescription = name },
        )
        Text(
            String.format(Locale.getDefault(), if (step < 1f) "%.1f" else "%.0f", shown), Modifier.width(36.dp),
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.End,
        )
    }
}

@Composable
private fun FontRow(font: ThemeCss.Font?, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).clickable(role = Role.Button, onClick = onClick).heightIn(min = 48.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(stringResource(R.string.theme_p_font), Modifier.width(112.dp), style = MaterialTheme.typography.bodyMedium)
        Text(
            fontLabel(font), Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge.copy(fontFamily = font?.family),
            maxLines = 1, overflow = TextOverflow.Ellipsis,
        )
        Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun fontLabel(font: ThemeCss.Font?): String = when (font) {
    null -> stringResource(R.string.theme_font_usual)
    ThemeCss.Stock.SERIF -> stringResource(R.string.theme_font_serif)
    ThemeCss.Stock.SANS -> stringResource(R.string.theme_font_sans)
    ThemeCss.Stock.MONO -> stringResource(R.string.theme_font_mono)
    ThemeCss.Stock.CURSIVE -> stringResource(R.string.theme_font_cursive)
    else -> font.cssName
}

@Composable
private fun Letter(letter: String, @StringRes label: Int, on: Boolean, style: TextStyle, onClick: () -> Unit) {
    val scheme = MaterialTheme.colorScheme
    val name = stringResource(label)
    Surface(
        shape = RoundedCornerShape(12.dp), color = if (on) scheme.secondaryContainer else Color.Transparent,
        contentColor = if (on) scheme.onSecondaryContainer else scheme.onSurfaceVariant, border = if (on) null else BorderStroke(1.dp, scheme.outlineVariant),
        modifier = Modifier.size(48.dp).clip(RoundedCornerShape(12.dp)).clickable(onClick = onClick).semantics {
            contentDescription = name
            role = Role.Switch
            selected = on
        },
    ) { Box(contentAlignment = Alignment.Center) { Text(letter, style = style.copy(fontSize = 20.sp)) } }
}

// ---- Fonts ----------------------------------------------------------------------------------------

/**
 * Every font there is, each written in itself, and a way to add a file. [mine]: whether a file
 * belongs here (the vault's, or the app's from the unlock screen) and so can be removed here.
 */
@Composable
fun FontPage(h: ThemeHandle, fonts: List<LoadedFont>, mine: (LoadedFont) -> Boolean, onAdd: (android.net.Uri, (LoadedFont) -> Unit) -> Unit, onRemove: (LoadedFont) -> Unit) {
    val now by rememberUpdatedState(h)
    val pick = { f: ThemeCss.Font -> now.set(now.fontName, if (f is LoadedFont) "\"${f.cssName}\"" else f.cssName) }
    // Phones disagree on what a font file is called: the bytes decide.
    val file = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> if (uri != null) onAdd(uri) { pick(it) } }
    Column(Modifier.padding(horizontal = 8.dp)) {
        FontLine(stringResource(R.string.theme_font_add), null, false, add = true) { file.launch(arrayOf("*/*")) }
        for (f in fonts) FontLine(f.cssName, f, h.font == f, onRemove = if (mine(f)) ({ onRemove(f) }) else null) { pick(f) }
        FontLine(fontLabel(null), null, h.font == null) { h.reset(h.fontName) }
        for (f in ThemeCss.Stock.entries) FontLine(fontLabel(f), f, h.font == f) { pick(f) }
    }
}

@Composable
private fun FontLine(name: String, font: ThemeCss.Font?, on: Boolean, add: Boolean = false, onRemove: (() -> Unit)? = null, onClick: () -> Unit) {
    val scheme = MaterialTheme.colorScheme
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).clickable(onClick = onClick).heightIn(min = 48.dp).padding(start = 8.dp)
            .semantics { selected = on },
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Box(Modifier.size(24.dp)) {
            if (add) Icon(Icons.Filled.Add, null, tint = scheme.primary) else if (on) Icon(Icons.Filled.Check, null, tint = scheme.primary)
        }
        Text(
            name, Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge.copy(fontFamily = font?.family),
            color = if (add) scheme.primary else scheme.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis,
        )
        if (onRemove != null) IconButton(onClick = onRemove) {
            Icon(Icons.Filled.Close, stringResource(R.string.theme_font_remove), Modifier.size(20.dp), tint = scheme.onSurfaceVariant)
        }
    }
}

// ---- The colour picker ----------------------------------------------------------------------------

/** Hue in degrees, saturation and brightness from 0 to 1. */
internal data class Hsv(val h: Float, val s: Float, val v: Float) {
    fun color() = Color.hsv(h.coerceIn(0f, 360f), s.coerceIn(0f, 1f), v.coerceIn(0f, 1f))
}

internal fun hsvOf(c: Color): Hsv {
    val max = maxOf(c.red, c.green, c.blue)
    val d = max - minOf(c.red, c.green, c.blue)
    val h = when {
        d == 0f -> 0f
        max == c.red -> 60 * (((c.green - c.blue) / d) + 6) % 360
        max == c.green -> 60 * ((c.blue - c.red) / d + 2)
        else -> 60 * ((c.red - c.green) / d + 4)
    }
    return Hsv(h, if (max == 0f) 0f else d / max, max)
}

private val SWATCHES = listOf(
    0xFFFFFFFF, 0xFFF6EFE0, 0xFF9E9E9E, 0xFF1E1E1E, 0xFF000000, 0xFFE53935, 0xFFFB8C00, 0xFFFDD835,
    0xFF43A047, 0xFF00897B, 0xFF1E88E5, 0xFF5E35B1, 0xFFD81B60, 0xFF6D4C41,
).map { Color(it) }

/** Shade and brightness in the field, hue in the bar, ready colours below. */
@Composable
fun ColorPicker(value: Color, near: List<Color>, onPick: (Color) -> Unit) {
    val solid = value.compositeOver(MaterialTheme.colorScheme.background)
    var hsv by remember { mutableStateOf(hsvOf(solid)) }
    // A colour from elsewhere; our own comes back rounded, and grey would lose its hue.
    val seen = remember { arrayOf(ThemeCss.hex(solid)) }
    val now = ThemeCss.hex(solid)
    if (now != seen[0]) {
        seen[0] = now
        if (ThemeCss.hex(hsv.color()) != now) hsv = hsvOf(solid).let { if (it.s == 0f) it.copy(h = hsv.h) else it }
    }
    val pick = { to: Hsv ->
        hsv = to
        onPick(to.color())
    }
    Column(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, bottom = 12.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
        val field = stringResource(R.string.theme_pick_shade)
        val bar = stringResource(R.string.theme_pick_hue)
        Canvas(
            Modifier.fillMaxWidth().height(140.dp).clip(RoundedCornerShape(12.dp)).semantics { contentDescription = field }
                .dragPoint { x, y -> pick(hsv.copy(s = x, v = 1 - y)) },
        ) {
            drawRect(Brush.horizontalGradient(listOf(Color.White, Hsv(hsv.h, 1f, 1f).color())))
            drawRect(Brush.verticalGradient(listOf(Color.Transparent, Color.Black)))
            thumb(Offset(hsv.s * size.width, (1 - hsv.v) * size.height))
        }
        Canvas(
            Modifier.fillMaxWidth().height(28.dp).clip(RoundedCornerShape(14.dp)).semantics { contentDescription = bar }
                // On grey the hue alone changes nothing to be seen, so it takes some shade with it.
                .dragPoint { x, _ -> pick(Hsv(x * 359.9f, if (hsv.s < 0.05f) 0.5f else hsv.s, if (hsv.v < 0.05f) 0.5f else hsv.v)) },
        ) {
            drawRect(Brush.horizontalGradient((0..6).map { Color.hsv(it * 60f % 360, 1f, 1f) }))
            thumb(Offset(hsv.h / 360 * size.width, size.height / 2))
        }
        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            for (c in (near + SWATCHES).distinct()) {
                val code = ThemeCss.hex(c)
                Surface(
                    shape = CircleShape, color = c, border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                    modifier = Modifier.size(36.dp).clip(CircleShape).clickable { onPick(c) }.semantics { contentDescription = code },
                ) {}
            }
        }
    }
}

/** The colour as a code, to read, copy or type. */
@Composable
fun ColorCode(value: Color, modifier: Modifier, onPick: (Color) -> Unit) {
    var typed by remember { mutableStateOf("") }
    Surface(shape = RoundedCornerShape(12.dp), color = MaterialTheme.colorScheme.surfaceContainerHighest, modifier = modifier) {
        Box(Modifier.padding(horizontal = 12.dp)) {
            SecureTextField(
                // What is typed stays as typed while it means the colour shown.
                if (typed.isNotEmpty() && ThemeCss.color(typed)?.let { it != value } != true) typed else ThemeCss.hex(value),
                { t ->
                    typed = t
                    ThemeCss.color(t)?.let(onPick)
                },
                stringResource(R.string.theme_color_code), Modifier.fillMaxWidth(), textSizeSp = 15f, plain = true, code = true,
            )
        }
    }
}

private fun androidx.compose.ui.graphics.drawscope.DrawScope.thumb(at: Offset) {
    val r = 9.dp.toPx()
    val p = Offset(at.x.coerceIn(r, size.width - r), at.y.coerceIn(r, size.height - r))
    drawCircle(Color.Black, r, p, style = Stroke(4.dp.toPx()))
    drawCircle(Color.White, r, p, style = Stroke(2.dp.toPx()))
}

/** Follows the finger from the first touch, both ways from 0 to 1; the page does not scroll along. */
@Composable
private fun Modifier.dragPoint(onPoint: (x: Float, y: Float) -> Unit): Modifier {
    val call by rememberUpdatedState(onPoint)
    return pointerInput(Unit) {
        fun at(p: Offset) = call((p.x / size.width).coerceIn(0f, 1f), (p.y / size.height).coerceIn(0f, 1f))
        awaitEachGesture {
            val down = awaitFirstDown()
            down.consume()
            at(down.position)
            while (true) {
                val change = awaitPointerEvent().changes.firstOrNull { it.id == down.id } ?: break
                if (!change.pressed) break
                change.consume()
                at(change.position)
            }
        }
    }
}

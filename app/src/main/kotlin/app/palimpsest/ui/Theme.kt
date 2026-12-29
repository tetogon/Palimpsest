package app.palimpsest.ui

import android.graphics.Typeface
import android.os.Build
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.isSpecified
import androidx.compose.ui.unit.sp
import app.palimpsest.AppSettings
import app.palimpsest.ui.ThemeCss.Part
import app.palimpsest.ui.ThemeCss.Style

// Ink-and-paper fallback for devices without Material You (Android < 12).
private val LightInk = lightColorScheme(
    primary = Color(0xFF3F51B5),
    onPrimary = Color.White,
    primaryContainer = Color(0xFFDDE1FF),
    onPrimaryContainer = Color(0xFF001257),
    secondary = Color(0xFF5B5D72),
    secondaryContainer = Color(0xFFE0E0F9),
    tertiary = Color(0xFF8E4A6B),
    background = Color(0xFFFBF8F3),
    surface = Color(0xFFFBF8F3),
    surfaceVariant = Color(0xFFE4E1EC),
    onSurfaceVariant = Color(0xFF46464F),
)

private val DarkInk = darkColorScheme(
    primary = Color(0xFFB9C3FF),
    onPrimary = Color(0xFF08218A),
    primaryContainer = Color(0xFF2A3BA0),
    onPrimaryContainer = Color(0xFFDDE1FF),
    secondary = Color(0xFFC4C5DD),
    secondaryContainer = Color(0xFF434659),
    tertiary = Color(0xFFFFB0D3),
    background = Color(0xFF131316),
    surface = Color(0xFF131316),
    surfaceVariant = Color(0xFF46464F),
    onSurfaceVariant = Color(0xFFC7C5D0),
)

/** Long-form reading and writing: a serif with generous line height. See [reading]. */
private val ReadingStyle = TextStyle(fontFamily = FontFamily.Serif, fontSize = READING_SP.sp, lineHeight = 28.sp)
const val READING_SP = 18f

private val AppTypography = Typography().let { t ->
    t.copy(
        headlineMedium = t.headlineMedium.copy(fontFamily = FontFamily.Serif, fontWeight = FontWeight.Medium),
        headlineSmall = t.headlineSmall.copy(fontFamily = FontFamily.Serif, fontWeight = FontWeight.Medium),
        titleLarge = t.titleLarge.copy(fontWeight = FontWeight.SemiBold),
    )
}

private fun Typography.with(f: FontFamily) = Typography(
    displayLarge.copy(fontFamily = f), displayMedium.copy(fontFamily = f), displaySmall.copy(fontFamily = f),
    headlineLarge.copy(fontFamily = f), headlineMedium.copy(fontFamily = f), headlineSmall.copy(fontFamily = f),
    titleLarge.copy(fontFamily = f), titleMedium.copy(fontFamily = f), titleSmall.copy(fontFamily = f),
    bodyLarge.copy(fontFamily = f), bodyMedium.copy(fontFamily = f), bodySmall.copy(fontFamily = f),
    labelLarge.copy(fontFamily = f), labelMedium.copy(fontFamily = f), labelSmall.copy(fontFamily = f),
)

// ---- What a theme of the user's own changes beyond the Material colours --------------------

/** The user's theme ([ThemeCss]) for everything [MaterialTheme] has no place for. */
class Look(
    /** Corners relative to the app's own: 1 as designed, 0 square. */
    val corners: Float = 1f,
    val font: ThemeCss.Font? = null,
    private val styles: Map<Part, Style> = emptyMap(),
) {
    operator fun get(part: Part): Style = styles[part] ?: Plain

    /** The font of headings and titles, which are set in a serif unless the theme says otherwise. */
    val headingFont: FontFamily get() = (font ?: ThemeCss.Stock.SERIF).family

    /** [part]'s font for a platform text field. */
    fun typeface(part: Part): Typeface = (this[part].font ?: font ?: ThemeCss.Stock.SERIF).typeface

    private companion object {
        val Plain = Style()
    }
}

private val LocalLook = staticCompositionLocalOf { Look() }

val look: Look @Composable get() = LocalLook.current

val ThemeCss.Font.family: FontFamily
    get() = when (this) {
        is LoadedFont -> composed
        ThemeCss.Stock.SANS -> FontFamily.SansSerif
        ThemeCss.Stock.MONO -> FontFamily.Monospace
        ThemeCss.Stock.CURSIVE -> FontFamily.Cursive
        else -> FontFamily.Serif
    }

/** The same for Android's own text views. */
val ThemeCss.Font.typeface: Typeface get() = if (this is LoadedFont) face else Typeface.create(cssName, Typeface.NORMAL)

/** The app's round corners, as round as the theme wants them. */
@Composable
fun rounded(corner: Dp): RoundedCornerShape = RoundedCornerShape(corner * look.corners)

@Composable
fun Style.shape(corner: Dp): RoundedCornerShape = radius?.let { RoundedCornerShape(it.dp) } ?: rounded(corner)

@Composable
fun Style.stroke(default: BorderStroke? = null): BorderStroke? {
    if (border == null && borderWidth == null) return default
    val width = borderWidth ?: 1f
    return if (width == 0f) null else BorderStroke(width.dp, border ?: MaterialTheme.colorScheme.outlineVariant)
}

/** [base] with what the theme sets for this part. */
fun Style.on(base: TextStyle): TextStyle = base.copy(
    color = color ?: base.color,
    fontFamily = font?.family ?: base.fontFamily,
    fontSize = size?.sp ?: base.fontSize,
    lineHeight = when {
        line != null -> ((size ?: base.fontSize.value) * line).sp
        size != null && base.lineHeight.isSpecified -> base.lineHeight * (size / base.fontSize.value)
        else -> base.lineHeight
    },
    fontWeight = weight?.let { FontWeight(it) } ?: base.fontWeight,
    fontStyle = italic?.let { if (it) FontStyle.Italic else FontStyle.Normal } ?: base.fontStyle,
)

/** The text of an entry. */
val reading: TextStyle
    @Composable get() = look.let { l -> l[Part.NOTE].on(l.font?.let { ReadingStyle.copy(fontFamily = it.family) } ?: ReadingStyle) }

/** The text colour for this part, null to keep [default]; readable when only the background is set. */
fun Style.text(default: Color): Color? {
    val back = background?.takeIf { it.alpha > 0.5f }?.copy(alpha = 1f) ?: return color
    return legible(color ?: default, back, if (color == null) 3f else MIN_CONTRAST)
}

/** [content] on the background and in the text colour the theme gives [part], if it does and [on]. */
@Composable
fun Themed(part: Part, on: Boolean = true, content: @Composable () -> Unit) {
    val s = look[part]
    if (!on || (s.background == null && s.color == null)) return content()
    val scheme = MaterialTheme.colorScheme
    val inner = remember(scheme, s) {
        val back = s.background?.compositeOver(scheme.background) ?: scheme.background
        scheme.on(back, legible(s.color ?: scheme.onSurface, back, if (s.color == null) 3f else MIN_CONTRAST))
    }
    MaterialTheme(colorScheme = inner) {
        CompositionLocalProvider(LocalContentColor provides inner.onSurface, content = content)
    }
}

// ---- Colours ------------------------------------------------------------------------------------

/** Below this text cannot be made out at all; a theme must not lock its author out of the app. */
private const val MIN_CONTRAST = 1.5f

private fun contrast(a: Color, b: Color): Float {
    val (x, y) = a.luminance() to b.luminance()
    return (maxOf(x, y) + 0.05f) / (minOf(x, y) + 0.05f)
}

private fun readable(on: Color) = if (contrast(Color.Black, on) > contrast(Color.White, on)) Color.Black else Color.White

/** [c] on [back], or black or white if it would not show. */
private fun legible(c: Color, back: Color, least: Float = MIN_CONTRAST): Color =
    c.compositeOver(back).let { if (contrast(it, back) < least) readable(back) else it }

/** Every neutral colour made from a background and the text on it. */
private fun ColorScheme.on(back: Color, text: Color): ColorScheme = copy(
    background = back, onBackground = text,
    surface = back, onSurface = text,
    surfaceDim = back, surfaceBright = lerp(back, text, 0.12f),
    surfaceContainerLowest = back,
    surfaceContainerLow = lerp(back, text, 0.04f),
    surfaceContainer = lerp(back, text, 0.06f),
    surfaceContainerHigh = lerp(back, text, 0.09f),
    surfaceContainerHighest = lerp(back, text, 0.13f),
    surfaceVariant = lerp(back, text, 0.13f),
    onSurfaceVariant = lerp(text, back, 0.25f),
    outline = lerp(text, back, 0.45f),
    outlineVariant = lerp(text, back, 0.78f),
    inverseSurface = text, inverseOnSurface = back,
)

/**
 * The whole scheme from the few colours a theme sets, the rest derived from them; with none
 * set it is the app's own. [base]: that own scheme, light or dark, whichever suits the theme's
 * background. A colour that could not be read on its background is replaced and named in
 * [unreadable].
 */
fun themeColors(set: Map<String, Color>, dark: Boolean, base: (dark: Boolean) -> ColorScheme, unreadable: (String) -> Unit = {}): ColorScheme {
    if (set.isEmpty()) return base(dark)
    val back = set["--background"]?.compositeOver(base(dark).background)
    var s = base(if (back != null) back.luminance() < 0.18f else dark)
    fun Color.checked(name: String, on: Color): Color = legible(this, on).also { if (it != compositeOver(on)) unreadable(name) }

    val ground = back ?: s.background
    if (back != null || "--text" in set) {
        s = s.on(ground, set["--text"]?.checked("--text", ground) ?: legible(s.onSurface, ground, 3f))
    }
    val text = s.onSurface
    set["--surface"]?.compositeOver(ground)?.let { c ->
        if (contrast(text, c) < MIN_CONTRAST) return@let unreadable("--surface")
        s = s.copy(
            surfaceContainerLow = c, surfaceContainer = c,
            surfaceContainerHigh = lerp(c, text, 0.05f), surfaceContainerHighest = lerp(c, text, 0.1f), surfaceVariant = lerp(c, text, 0.1f),
        )
    }
    set["--surface-high"]?.compositeOver(ground)?.let { c ->
        if (contrast(text, c) < MIN_CONTRAST) return@let unreadable("--surface-high")
        s = s.copy(surfaceContainerHigh = c, surfaceContainerHighest = c, surfaceVariant = c)
    }
    set["--muted"]?.checked("--muted", ground)?.let { s = s.copy(onSurfaceVariant = it, outline = it) }
    set["--border"]?.compositeOver(ground)?.let { s = s.copy(outlineVariant = it) }

    val accent = set["--accent"]?.checked("--accent", ground)
    if (accent != null || back != null) {
        val c = accent ?: legible(s.primary, ground, 2f)
        s = s.copy(
            primary = c, onPrimary = readable(c), surfaceTint = c, inversePrimary = lerp(c, ground, 0.4f),
            primaryContainer = lerp(ground, c, 0.28f), secondaryContainer = lerp(ground, c, 0.18f),
            secondary = lerp(c, text, 0.4f), onSecondary = ground,
        )
        if (accent != null) s = s.copy(tertiary = c)
    }
    set["--accent-text"]?.checked("--accent-text", s.primary)?.let { s = s.copy(onPrimary = it) }
    set["--accent-soft"]?.compositeOver(ground)?.let { s = s.copy(primaryContainer = it, secondaryContainer = it) }
    set["--second"]?.checked("--second", ground)?.let { s = s.copy(tertiary = it) }
    set["--error"]?.checked("--error", ground)?.let { s = s.copy(error = it, onError = readable(it), errorContainer = lerp(ground, it, 0.2f)) }
    s = s.copy(onTertiary = readable(s.tertiary), tertiaryContainer = lerp(ground, s.tertiary, 0.28f))
    return s.copy(
        onPrimaryContainer = legible(text, s.primaryContainer, 3f),
        onSecondaryContainer = legible(text, s.secondaryContainer, 3f),
        onTertiaryContainer = legible(text, s.tertiaryContainer, 3f),
        onErrorContainer = legible(text, s.errorContainer, 3f),
    )
}

/** What the variables a theme leaves out come to, for its `var()`. */
internal fun ColorScheme.variables() = mapOf(
    "--background" to background, "--text" to onSurface, "--muted" to onSurfaceVariant,
    "--accent" to primary, "--accent-text" to onPrimary, "--accent-soft" to primaryContainer, "--second" to tertiary,
    "--surface" to surfaceContainerLow, "--surface-high" to surfaceContainerHigh, "--border" to outlineVariant, "--error" to error,
)

/** A theme ready to draw with, for one mode. */
class Dressed(val scheme: ColorScheme, val look: Look, val problems: List<ThemeCss.Problem>)

fun dress(sheet: ThemeCss.Sheet, dark: Boolean, base: (dark: Boolean) -> ColorScheme, fonts: List<ThemeCss.Font> = emptyList()): Dressed {
    val v = ThemeCss.values(sheet, dark, fonts)
    val problems = v.problems.toMutableList()
    val scheme = themeColors(v.colors, dark, base) { name ->
        val line = sheet.declarations.lastOrNull { it.part == null && it.name == name && (it.dark == null || it.dark == dark) }?.line ?: 1
        problems += ThemeCss.Problem(line, ThemeCss.Reason.UNREADABLE, name)
    }
    val styles = ThemeCss.styles(sheet, dark, scheme.variables(), problems, fonts)
    return Dressed(scheme, Look(v.radius?.div(16f) ?: 1f, v.font, styles), problems)
}

/** The app's own colours: from the wallpaper where the phone has that. */
@Composable
fun baseColors(): (dark: Boolean) -> ColorScheme {
    val context = LocalContext.current
    return remember(context) {
        { dark ->
            when {
                Build.VERSION.SDK_INT >= 31 && dark -> dynamicDarkColorScheme(context)
                Build.VERSION.SDK_INT >= 31 -> dynamicLightColorScheme(context)
                dark -> DarkInk
                else -> LightInk
            }
        }
    }
}

@Composable
fun AppSettings.ThemeMode.isDark(): Boolean = when (this) {
    AppSettings.ThemeMode.SYSTEM -> isSystemInDarkTheme()
    AppSettings.ThemeMode.LIGHT -> false
    AppSettings.ThemeMode.DARK -> true
}

/** [css]: the user's own theme, empty for the app's; [fonts]: the files it can name. */
@Composable
fun PalimpsestTheme(dark: Boolean, css: String, fonts: List<ThemeCss.Font> = emptyList(), content: @Composable () -> Unit) {
    val base = baseColors()
    val dressed = remember(css, dark, base, fonts) {
        if (css.isBlank()) Dressed(base(dark), Look(), emptyList()) else dress(ThemeCss.parse(css), dark, base, fonts)
    }
    val corners = dressed.look.corners
    MaterialTheme(
        colorScheme = dressed.scheme,
        typography = remember(dressed) { dressed.look.font?.let { AppTypography.with(it.family) } ?: AppTypography },
        shapes = remember(corners) {
            fun of(dp: Int) = RoundedCornerShape((dp * corners).dp)
            Shapes(of(4), of(8), of(12), of(16), of(28))
        },
    ) { CompositionLocalProvider(LocalLook provides dressed.look, content = content) }
}

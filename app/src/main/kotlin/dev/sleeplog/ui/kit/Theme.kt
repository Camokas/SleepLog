package dev.sleeplog.ui.kit

import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.text.selection.LocalTextSelectionColors
import androidx.compose.foundation.text.selection.TextSelectionColors
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.sp
import dev.sleeplog.R
import dev.sleeplog.core.Accent
import dev.sleeplog.core.Level

@Immutable
data class TermColors(
    val bg: Color,
    val panel: Color,
    val raised: Color,
    val border: Color,
    val text: Color,
    val dim: Color,
    val faint: Color,
    /** Main highlight: sleep, selection, primary actions. */
    val accent: Color,
    /** Second data colour (daytime sleepiness, goal lines). */
    val second: Color,
    val ok: Color,
    val info: Color,
    val warn: Color,
    val err: Color,
) {
    fun level(level: Level): Color = when (level) {
        Level.OK -> ok
        Level.INFO -> info
        Level.WARN -> warn
        Level.ERR -> err
    }

    /** Good → bad colour for a 0..100 score. */
    fun score(value: Int): Color = when {
        value >= 75 -> ok
        value >= 50 -> warn
        else -> err
    }
}

fun termColors(accent: Accent): TermColors {
    val main = when (accent) {
        Accent.GREEN -> Color(0xFF5CF28A)
        Accent.AMBER -> Color(0xFFFFB84D)
        Accent.CYAN -> Color(0xFF55D6FF)
        Accent.VIOLET -> Color(0xFFC3A0FF)
    }
    val second = when (accent) {
        Accent.GREEN -> Color(0xFFFFB84D)
        Accent.AMBER -> Color(0xFF55D6FF)
        Accent.CYAN -> Color(0xFFFFB84D)
        Accent.VIOLET -> Color(0xFF6EE7C8)
    }
    return TermColors(
        bg = Color(0xFF0A0D0B),
        panel = Color(0xFF101511),
        raised = Color(0xFF182019),
        border = Color(0xFF27332B),
        text = Color(0xFFD3E0D7),
        dim = Color(0xFF8A9D91),
        faint = Color(0xFF55655B),
        accent = main,
        second = second,
        ok = Color(0xFF5CF28A),
        info = Color(0xFF6CC7FF),
        warn = Color(0xFFFFC857),
        err = Color(0xFFFF6E6E),
    )
}

val Mono = FontFamily(
    Font(R.font.jbmono_regular, FontWeight.Normal),
    Font(R.font.jbmono_bold, FontWeight.Bold),
)

fun monoStyle(color: Color, size: TextUnit = 13.sp, bold: Boolean = false): TextStyle = TextStyle(
    color = color,
    fontSize = size,
    lineHeight = size * 1.35f,
    fontFamily = Mono,
    fontWeight = if (bold) FontWeight.Bold else FontWeight.Normal,
    // Ligatures would glue "->" or "--" together and break the column look.
    fontFeatureSettings = "liga 0, calt 0",
)

/** User preferences that components need deep in the tree. */
@Immutable
data class UiPrefs(val animations: Boolean = true, val haptics: Boolean = true)

private val LocalTermColors = staticCompositionLocalOf { termColors(Accent.GREEN) }
val LocalUiPrefs = staticCompositionLocalOf { UiPrefs() }

object Term {
    val colors: TermColors
        @Composable @ReadOnlyComposable get() = LocalTermColors.current
    val prefs: UiPrefs
        @Composable @ReadOnlyComposable get() = LocalUiPrefs.current
}

/** Large system font sizes are honoured up to this factor; beyond it the layout would break. */
private const val MAX_FONT_SCALE = 1.2f

@Composable
fun TermTheme(accent: Accent, prefs: UiPrefs, content: @Composable () -> Unit) {
    val colors = remember(accent) { termColors(accent) }
    val density = LocalDensity.current
    val clamped = remember(density.density, density.fontScale) {
        if (density.fontScale <= MAX_FONT_SCALE) density else Density(density.density, MAX_FONT_SCALE)
    }
    val indication = remember(colors) { PressIndication(colors.accent) }
    val selection = remember(colors) {
        TextSelectionColors(handleColor = colors.accent, backgroundColor = colors.accent.copy(alpha = 0.3f))
    }
    CompositionLocalProvider(
        LocalTermColors provides colors,
        LocalUiPrefs provides prefs,
        LocalDensity provides clamped,
        LocalIndication provides indication,
        LocalTextSelectionColors provides selection,
        content = content,
    )
}

/** Short vibration for taps and wheel ticks, honouring the in-app switch. Needs no permission. */
@Composable
fun rememberHaptic(): () -> Unit {
    val view = LocalView.current
    val enabled = Term.prefs.haptics
    return remember(view, enabled) {
        {
            if (enabled) view.performHapticFeedback(android.view.HapticFeedbackConstants.CLOCK_TICK)
        }
    }
}

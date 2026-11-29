package dev.sleeplog.ui.kit

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.animateIntAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * A progress bar drawn as a row of terminal cells: ████████░░░░
 * Drawn instead of typed so it lines up identically on every screen.
 */
@Composable
fun BlockBar(
    fraction: Float,
    modifier: Modifier = Modifier,
    color: Color = Term.colors.accent,
    height: Dp = 12.dp,
    cell: Dp = 7.dp,
    animate: Boolean = true,
) {
    val target = fraction.coerceIn(0f, 1f)
    // Saveable: scrolling a bar out of view and back must not replay its animation.
    var shown by rememberSaveable { mutableStateOf(if (animate) 0f else target) }
    LaunchedEffect(target) { shown = target }
    val value by animateFloatAsState(
        targetValue = if (animate && Term.prefs.animations) shown else target,
        animationSpec = if (animate && Term.prefs.animations) tween(600) else snap(),
        label = "bar",
    )
    val empty = Term.colors.border
    Canvas(modifier.height(height)) {
        val gap = 2.dp.toPx()
        val count = max(1, ((size.width + gap) / (cell.toPx() + gap)).toInt())
        val width = (size.width - gap * (count - 1)) / count
        val filled = (value * count).roundToInt()
        for (i in 0 until count) {
            drawRect(
                color = if (i < filled) color else empty,
                topLeft = Offset(i * (width + gap), 0f),
                size = Size(width, size.height),
            )
        }
    }
}

// 3×5 pixel font.
private val GLYPHS: Map<Char, Array<String>> = mapOf(
    '0' to arrayOf("###", "#.#", "#.#", "#.#", "###"),
    '1' to arrayOf(".#.", "##.", ".#.", ".#.", "###"),
    '2' to arrayOf("###", "..#", "###", "#..", "###"),
    '3' to arrayOf("###", "..#", "###", "..#", "###"),
    '4' to arrayOf("#.#", "#.#", "###", "..#", "..#"),
    '5' to arrayOf("###", "#..", "###", "..#", "###"),
    '6' to arrayOf("###", "#..", "###", "#.#", "###"),
    '7' to arrayOf("###", "..#", "..#", ".#.", ".#."),
    '8' to arrayOf("###", "#.#", "###", "#.#", "###"),
    '9' to arrayOf("###", "#.#", "###", "..#", "###"),
    ':' to arrayOf(".", "#", ".", "#", "."),
    '-' to arrayOf("...", "...", "###", "...", "..."),
)

private fun glyphColumns(text: String): Int =
    text.sumOf { (GLYPHS[it]?.get(0)?.length ?: 1) + 1 } - 1

/** Huge block digits, e.g. the length of last night. */
@Composable
fun BigText(
    text: String,
    modifier: Modifier = Modifier,
    color: Color = Term.colors.accent,
    pixel: Dp = 9.dp,
) {
    val columns = max(1, glyphColumns(text))
    Canvas(
        modifier
            .size(width = pixel * columns, height = pixel * 5)
            .semantics { contentDescription = text },
    ) {
        val p = pixel.toPx()
        val gap = p * 0.14f
        var x = 0
        for (ch in text) {
            val glyph = GLYPHS[ch] ?: continue
            for (row in 0 until 5) {
                for (col in glyph[row].indices) {
                    val on = glyph[row][col] == '#'
                    if (on) drawRect(color, Offset((x + col) * p, row * p), Size(p - gap, p - gap))
                }
            }
            x += glyph[0].length + 1
        }
    }
}

/** Counts from zero to [minutes] when it first appears and between changes. */
@Composable
fun BigDuration(minutes: Int, modifier: Modifier = Modifier, color: Color = Term.colors.accent, pixel: Dp = 9.dp) {
    val animate = Term.prefs.animations
    var target by rememberSaveable { mutableStateOf(if (animate) 0 else minutes) }
    LaunchedEffect(minutes) { target = minutes }
    val shown by animateIntAsState(
        targetValue = if (animate) target else minutes,
        animationSpec = if (animate) tween(700) else snap(),
        label = "duration",
    )
    BigText("${shown / 60}:${(shown % 60).toString().padStart(2, '0')}", modifier, color, pixel)
}

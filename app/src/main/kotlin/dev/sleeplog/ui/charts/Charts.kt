package dev.sleeplog.ui.charts

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.sleeplog.core.Fmt
import dev.sleeplog.core.GOAL_TOLERANCE
import dev.sleeplog.core.Grain
import dev.sleeplog.core.Point
import dev.sleeplog.core.Series
import dev.sleeplog.core.Settings
import dev.sleeplog.core.clockDiff
import dev.sleeplog.ui.kit.Term
import dev.sleeplog.ui.kit.monoStyle
import dev.sleeplog.ui.kit.rememberGrow
import dev.sleeplog.ui.sleepColor
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

private val AXIS_LEFT = 40.dp
private val AXIS_BOTTOM = 18.dp

/** Maps a column index to pixels inside the plot area. */
private class Frame(val plot: Rect, count: Int) {
    val slot: Float = plot.width / max(1, count)
    fun centre(index: Int): Float = plot.left + slot * (index + 0.5f)
}

/**
 * Shared base: axis space, the highlighted column and touch selection
 * (tap or slide sideways to inspect a day).
 */
@Composable
private fun SeriesCanvas(
    series: Series,
    selected: Int,
    onSelect: (Int) -> Unit,
    description: String,
    height: Dp,
    draw: DrawScope.(Frame, TextMeasurer) -> Unit,
) {
    val c = Term.colors
    val measurer = rememberTextMeasurer(cacheSize = 64)
    val select by rememberUpdatedState(onSelect)
    val count = series.points.size
    Canvas(
        Modifier
            .fillMaxWidth()
            .height(height)
            .testTag("chart:$description")
            .semantics { contentDescription = description }
            .pointerInput(count) {
                detectTapGestures { offset ->
                    val left = AXIS_LEFT.toPx()
                    val slot = (size.width - left) / max(1, count)
                    select(((offset.x - left) / slot).toInt().coerceIn(0, count - 1))
                }
            }
            .pointerInput(count) {
                detectHorizontalDragGestures { change, _ ->
                    val left = AXIS_LEFT.toPx()
                    val slot = (size.width - left) / max(1, count)
                    select(((change.position.x - left) / slot).toInt().coerceIn(0, count - 1))
                    change.consume()
                }
            },
    ) {
        val plot = Rect(AXIS_LEFT.toPx(), 6.dp.toPx(), size.width, size.height - AXIS_BOTTOM.toPx())
        val frame = Frame(plot, count)
        if (selected in 0 until count) {
            drawRect(
                c.text.copy(alpha = 0.09f),
                Offset(plot.left + frame.slot * selected, plot.top),
                Size(max(frame.slot, 2.dp.toPx()), plot.height),
            )
        }
        draw(frame, measurer)
        drawDates(series, frame, measurer, c.faint)
        if (selected in 0 until count) {
            val x = frame.centre(selected)
            drawLine(c.text.copy(alpha = 0.35f), Offset(x, plot.top), Offset(x, plot.bottom), 1.dp.toPx())
        }
    }
}

private fun DrawScope.label(measurer: TextMeasurer, text: String, x: Float, y: Float, color: Color) {
    val layout = measurer.measure(text, monoStyle(color, 9.sp))
    val left = x.coerceIn(0f, max(0f, size.width - layout.size.width))
    drawText(layout, topLeft = Offset(left, y))
}

private fun DrawScope.yLabel(measurer: TextMeasurer, text: String, y: Float, color: Color) {
    val layout = measurer.measure(text, monoStyle(color, 9.sp))
    drawText(
        layout,
        topLeft = Offset(
            max(0f, AXIS_LEFT.toPx() - layout.size.width - 6.dp.toPx()),
            (y - layout.size.height / 2f).coerceIn(0f, size.height - layout.size.height),
        ),
    )
}

private fun DrawScope.drawDates(series: Series, frame: Frame, measurer: TextMeasurer, color: Color) {
    val count = series.points.size
    if (count == 0) return
    // As many evenly spaced labels as fit without touching.
    val fit = max(2, (frame.plot.width / 52.dp.toPx()).toInt())
    val step = max(1, ceil(count / fit.toFloat()).toInt())
    var i = count - 1
    while (i >= 0) {
        val p = series.points[i]
        val longRange = series.grain != Grain.DAY && series.from.year != series.to.year
        val text = if (series.grain == Grain.MONTH || longRange) {
            "${Fmt.monthShort(p.from)} ${(p.from.year % 100).toString().padStart(2, '0')}"
        } else Fmt.dayMonth(p.from)
        val width = measurer.measure(text, monoStyle(color, 9.sp)).size.width
        val x = frame.centre(i) - width / 2f
        if (x >= frame.plot.left - 8.dp.toPx() || i == 0) {
            label(measurer, text, max(x, frame.plot.left - 8.dp.toPx()), frame.plot.bottom + 4.dp.toPx(), color)
        }
        i -= step
    }
}

private fun DrawScope.grid(y: Float, frame: Frame, color: Color) {
    drawLine(color, Offset(frame.plot.left, y), Offset(frame.plot.right, y), 1.dp.toPx())
}

private fun DrawScope.dashed(y: Float, frame: Frame, color: Color) {
    drawLine(
        color,
        Offset(frame.plot.left, y),
        Offset(frame.plot.right, y),
        strokeWidth = 1.5.dp.toPx(),
        pathEffect = PathEffect.dashPathEffect(floatArrayOf(5.dp.toPx(), 4.dp.toPx())),
    )
}

/** Line through the values; gaps in the data break it. */
private fun DrawScope.lineSeries(
    values: List<Float?>,
    frame: Frame,
    toY: (Float) -> Float,
    color: Color,
    dots: Boolean,
    width: Float,
) {
    val path = Path()
    var drawing = false
    values.forEachIndexed { i, v ->
        if (v == null) {
            drawing = false
        } else {
            val x = frame.centre(i)
            val y = toY(v)
            if (drawing) path.lineTo(x, y) else path.moveTo(x, y)
            // A point without neighbours would otherwise be invisible.
            val lonely = values.getOrNull(i - 1) == null && values.getOrNull(i + 1) == null
            if (dots || lonely) drawCircle(color, width * 1.4f, Offset(x, y))
            drawing = true
        }
    }
    drawPath(path, color, style = Stroke(width, cap = StrokeCap.Round, join = StrokeJoin.Round))
}

/** Average of the last 7 columns that have data. */
private fun rolling(points: List<Point>): List<Float?> = points.indices.map { i ->
    if (points[i].duration == null) return@map null
    var sum = 0
    var n = 0
    for (j in max(0, i - 6)..i) points[j].duration?.let { sum += it; n++ }
    if (n < 3) null else sum.toFloat() / n
}

@Composable
fun DurationChart(series: Series, settings: Settings, selected: Int, onSelect: (Int) -> Unit) {
    val c = Term.colors
    val goal = settings.goal
    val grow = rememberGrow(series)
    val average = remember(series) { if (series.grain == Grain.DAY && series.points.size >= 14) rolling(series.points) else null }
    SeriesCanvas(series, selected, onSelect, "длительность сна", 180.dp) { frame, measurer ->
        val plot = frame.plot
        val longest = series.points.maxOfOrNull { it.duration ?: 0 } ?: 0
        val topHours = ceil((max(longest, goal) + 45) / 60f / 2f).toInt() * 2
        val top = topHours * 60f
        fun y(v: Float) = plot.bottom - plot.height * v / top
        val every = if (topHours > 14) 4 else 2
        for (h in 0..topHours step every) {
            grid(y(h * 60f), frame, c.border.copy(alpha = 0.7f))
            yLabel(measurer, "${h}ч", y(h * 60f), c.faint)
        }
        val width = min(frame.slot * 0.7f, 22.dp.toPx()).coerceAtLeast(1f)
        series.points.forEachIndexed { i, p ->
            val d = p.duration ?: return@forEachIndexed
            val h = plot.height * d / top * grow
            drawRect(
                c.sleepColor(d, goal).copy(alpha = if (average != null) 0.75f else 0.95f),
                Offset(frame.centre(i) - width / 2, plot.bottom - h),
                Size(width, h),
            )
        }
        dashed(y(goal.toFloat()), frame, c.second)
        if (average != null) {
            lineSeries(average.map { it?.let { v -> v * grow } }, frame, ::y, c.text, false, 1.8.dp.toPx())
        }
    }
}

/** Where each night sits on the clock: a bar from bedtime down to wake-up. */
@Composable
fun SleepWindowChart(series: Series, settings: Settings, selected: Int, onSelect: (Int) -> Unit) {
    val c = Term.colors
    val grow = rememberGrow(series)
    val goal = settings.goal
    val mid = settings.targetMid
    SeriesCanvas(series, selected, onSelect, "окно сна", 210.dp) { frame, measurer ->
        val plot = frame.plot
        // Everything is measured as minutes before/after the middle of the desired window.
        var low = -goal / 2
        var high = goal / 2
        for (p in series.points) {
            val bed = p.bed ?: continue
            val start = clockDiff(bed, mid)
            low = min(low, start)
            high = max(high, start + (p.mainDuration ?: 0))
        }
        val firstHour = floor((mid + low - 30) / 60f).toInt() * 60
        val lastHour = ceil((mid + high + 30) / 60f).toInt() * 60
        val from = (firstHour - mid).toFloat()
        val to = (lastHour - mid).toFloat()
        fun y(offset: Float) = plot.top + plot.height * (offset - from) / (to - from)

        val every = if (lastHour - firstHour > 14 * 60) 180 else 120
        var mark = firstHour
        while (mark <= lastHour) {
            val yy = y((mark - mid).toFloat())
            grid(yy, frame, c.border.copy(alpha = 0.7f))
            yLabel(measurer, Fmt.time(mark), yy, c.faint)
            mark += every
        }
        val targetTop = y(-goal / 2f)
        val targetBottom = y(-goal / 2f + goal)
        drawRect(c.second.copy(alpha = 0.07f), Offset(plot.left, targetTop), Size(plot.width, targetBottom - targetTop))
        dashed(targetTop, frame, c.second.copy(alpha = 0.8f))
        dashed(targetBottom, frame, c.second.copy(alpha = 0.8f))

        val width = min(frame.slot * 0.65f, 16.dp.toPx()).coerceAtLeast(1f)
        val radius = CornerRadius(min(width / 2, 4.dp.toPx()))
        clipRect(plot.left, plot.top, plot.right, plot.bottom) {
            series.points.forEachIndexed { i, p ->
                val bed = p.bed ?: return@forEachIndexed
                val length = p.mainDuration ?: return@forEachIndexed
                val start = clockDiff(bed, mid)
                val x = frame.centre(i) - width / 2
                drawRoundRect(
                    c.sleepColor(p.duration ?: length, goal),
                    Offset(x, y(start.toFloat())),
                    Size(width, (y(start + length * grow) - y(start.toFloat())).coerceAtLeast(1f)),
                    radius,
                )
                // Most naps fall outside the night-time axis, so a day with one gets a mark below.
                if (p.naps.isNotEmpty()) {
                    drawCircle(c.info, 3.dp.toPx(), Offset(frame.centre(i), plot.bottom - 4.dp.toPx()))
                }
            }
        }
    }
}

@Composable
fun RatingChart(series: Series, selected: Int, onSelect: (Int) -> Unit) {
    val c = Term.colors
    val grow = rememberGrow(series)
    SeriesCanvas(series, selected, onSelect, "самочувствие", 160.dp) { frame, measurer ->
        val plot = frame.plot
        // A little head room so dots at 0 and 10 are not cut in half.
        fun y(v: Float) = plot.bottom - 3.dp.toPx() - (plot.height - 6.dp.toPx()) * v / 10f
        for (v in listOf(0, 5, 10)) {
            grid(y(v.toFloat()), frame, c.border.copy(alpha = 0.7f))
            yLabel(measurer, v.toString(), y(v.toFloat()), c.faint)
        }
        val dots = series.points.size <= 45
        val width = if (dots) 2.dp.toPx() else 1.5.dp.toPx()
        lineSeries(series.points.map { p -> p.sleepy?.let { it.toFloat() * grow } }, frame, ::y, c.second, dots, width)
        lineSeries(series.points.map { p -> p.rested?.let { it.toFloat() * grow } }, frame, ::y, c.accent, dots, width)
    }
}

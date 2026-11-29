package dev.sleeplog.ui.charts

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.sleeplog.core.Day
import dev.sleeplog.core.Fmt
import dev.sleeplog.core.GOAL_TOLERANCE
import dev.sleeplog.ui.kit.TText
import dev.sleeplog.ui.kit.Term
import dev.sleeplog.ui.kit.TermColors
import dev.sleeplog.ui.kit.monoStyle
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.temporal.ChronoUnit
import java.time.temporal.TemporalAdjusters

enum class HeatMetric(val label: String) { SLEEP("сон"), RESTED("бодрость"), SLEEPY("сонливость") }

private val CELL = 17.dp
private val GAP = 3.dp
private val HEADER = 14.dp
private const val MIN_WEEKS = 26

/** 0 = best … 3 = worst, or null when there is nothing to show. */
fun heatLevel(day: Day?, metric: HeatMetric, goal: Int): Int? {
    if (day == null) return null
    return when (metric) {
        HeatMetric.SLEEP -> when {
            day.total >= goal - GOAL_TOLERANCE -> 0
            day.total >= goal - 60 -> 1
            day.total >= goal - 120 -> 2
            else -> 3
        }
        HeatMetric.RESTED -> day.rested?.let { if (it >= 8) 0 else if (it >= 6) 1 else if (it >= 4) 2 else 3 }
        HeatMetric.SLEEPY -> day.sleepy?.let { if (it <= 2) 0 else if (it <= 4) 1 else if (it <= 7) 2 else 3 }
    }
}

private fun TermColors.heat(level: Int): Color = when (level) {
    0 -> accent
    1 -> accent.copy(alpha = 0.5f)
    2 -> warn.copy(alpha = 0.8f)
    else -> err.copy(alpha = 0.9f)
}

/** One square per day, a column per week; the newest week is on the right. */
@Composable
fun Heatmap(
    days: Map<LocalDate, Day>,
    first: LocalDate?,
    today: LocalDate,
    metric: HeatMetric,
    goal: Int,
    selected: LocalDate?,
    onSelect: (LocalDate) -> Unit,
) {
    val c = Term.colors
    val measurer = rememberTextMeasurer(cacheSize = 32)
    val thisMonday = today.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))
    val firstMonday = (first ?: today).with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))
    val weeks = maxOf(MIN_WEEKS, ChronoUnit.WEEKS.between(firstMonday, thisMonday).toInt() + 1)
    val select by rememberUpdatedState(onSelect)

    Row {
        Column(Modifier.padding(top = HEADER, end = 6.dp), verticalArrangement = Arrangement.spacedBy(GAP)) {
            for (i in 0..6) {
                TText(
                    if (i % 2 == 0) Fmt.weekdayByIndex(i) else "",
                    color = c.faint,
                    size = 9.sp,
                    modifier = Modifier.height(CELL).width(16.dp),
                    maxLines = 1,
                )
            }
        }
        // Reversed so that it opens on the current week and scrolls back into the past.
        LazyRow(reverseLayout = true, modifier = Modifier.testTag("heatmap")) {
            items(weeks, key = { thisMonday.minusWeeks(it.toLong()).toEpochDay() }) { index ->
                val monday = thisMonday.minusWeeks(index.toLong())
                Canvas(
                    Modifier
                        .size(width = CELL + GAP, height = HEADER + (CELL + GAP) * 7)
                        .pointerInput(monday, today) {
                            detectTapGestures { offset ->
                                val row = ((offset.y - HEADER.toPx()) / (CELL + GAP).toPx()).toInt()
                                if (offset.y >= HEADER.toPx() && row in 0..6) {
                                    val date = monday.plusDays(row.toLong())
                                    if (date <= today) select(date)
                                }
                            }
                        },
                ) {
                    // A month label above the week that contains its first day.
                    val end = monday.plusDays(6)
                    if (end.dayOfMonth <= 7) {
                        val text = if (end.monthValue == 1) "${end.year % 100}'" else Fmt.monthShort(end)
                        val layout = measurer.measure(text, monoStyle(c.dim, 9.sp), softWrap = false, maxLines = 1)
                        drawText(layout, topLeft = Offset(0f, 0f))
                    }
                    for (row in 0..6) {
                        val date = monday.plusDays(row.toLong())
                        if (date > today) continue
                        val level = heatLevel(days[date], metric, goal)
                        val topLeft = Offset(0f, (HEADER + (CELL + GAP) * row).toPx())
                        val cell = Size(CELL.toPx(), CELL.toPx())
                        val radius = CornerRadius(3.dp.toPx())
                        drawRoundRect(level?.let { c.heat(it) } ?: c.raised, topLeft, cell, radius)
                        if (date == selected) {
                            drawRoundRect(c.text, topLeft, cell, radius, style = Stroke(2.dp.toPx()))
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun HeatLegend(metric: HeatMetric) {
    val c = Term.colors
    val labels = when (metric) {
        HeatMetric.SLEEP -> listOf("в цель", "−1ч", "−2ч", "меньше")
        HeatMetric.RESTED -> listOf("8–10", "6–7", "4–5", "0–3")
        HeatMetric.SLEEPY -> listOf("0–2", "3–4", "5–7", "8–10")
    }
    Row(Modifier.padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        labels.forEachIndexed { i, label ->
            Row {
                Canvas(Modifier.padding(top = 2.dp).size(10.dp)) {
                    drawRoundRect(c.heat(i), cornerRadius = CornerRadius(2.dp.toPx()))
                }
                Spacer(Modifier.width(4.dp))
                TText(label, color = c.dim, size = 10.sp, maxLines = 1)
            }
        }
    }
}

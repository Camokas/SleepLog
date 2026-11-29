package dev.sleeplog.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.sleeplog.ReadyState
import dev.sleeplog.core.Fmt
import dev.sleeplog.core.Grain
import dev.sleeplog.core.PlotPeriod
import dev.sleeplog.core.Point
import dev.sleeplog.core.buildSeries
import dev.sleeplog.core.maxPage
import dev.sleeplog.ui.charts.DurationChart
import dev.sleeplog.ui.charts.HeatLegend
import dev.sleeplog.ui.charts.HeatMetric
import dev.sleeplog.ui.charts.Heatmap
import dev.sleeplog.ui.charts.RatingChart
import dev.sleeplog.ui.charts.SleepWindowChart
import dev.sleeplog.ui.kit.ChipRow
import dev.sleeplog.ui.kit.Panel
import dev.sleeplog.ui.kit.PanelShape
import dev.sleeplog.ui.kit.Prompt
import dev.sleeplog.ui.kit.TText
import dev.sleeplog.ui.kit.Term
import dev.sleeplog.ui.kit.TermButton
import java.time.LocalDate

@Composable
fun PlotScreen(state: ReadyState, onAdd: (LocalDate) -> Unit, onEdit: (String) -> Unit) {
    val c = Term.colors
    var period by rememberSaveable { mutableStateOf(PlotPeriod.MONTH) }
    var page by rememberSaveable { mutableIntStateOf(0) }
    val pages = remember(state.days, period, state.today) { maxPage(state.days, period, state.today) }
    val shownPage = page.coerceIn(0, pages)
    val series = remember(state.days, period, state.today, shownPage) {
        buildSeries(state.days, period, state.today, shownPage)
    }
    // Remembered by date, so it stays on the same day when records change.
    var picked by rememberSaveable(period, shownPage) { mutableStateOf<Long?>(null) }
    val selected = remember(series, picked) {
        val byPick = picked?.let { day -> series.points.indexOfFirst { day >= it.from.toEpochDay() && day <= it.to.toEpochDay() } }
        byPick?.takeIf { it >= 0 } ?: series.points.indexOfLast { it.nights > 0 }.takeIf { it >= 0 }
            ?: series.points.lastIndex
    }
    val select: (Int) -> Unit = { i -> series.points.getOrNull(i)?.let { picked = it.from.toEpochDay() } }

    var metric by rememberSaveable { mutableStateOf(HeatMetric.SLEEP) }
    var heatDay by rememberSaveable { mutableStateOf<Long?>(null) }

    ScreenList {
        item(key = "prompt") { Prompt("plot --sleep", trailing = series.grain.label) }
        item(key = "period") {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                ChipRow(PlotPeriod.entries, period, { it.label }, {
                    period = it
                    page = 0
                }, Modifier.fillMaxWidth())
                Row(verticalAlignment = Alignment.CenterVertically) {
                    TermButton("<", { page = shownPage + 1 }, enabled = shownPage < pages)
                    TText(
                        "${Fmt.smartDate(series.from, state.today)} — ${Fmt.smartDate(series.to, state.today)}",
                        modifier = Modifier.weight(1f).testTag("range"),
                        align = TextAlign.Center,
                        bold = true,
                        maxLines = 1,
                    )
                    TermButton(">", { page = shownPage - 1 }, enabled = shownPage > 0)
                }
            }
        }
        // Stays on top while scrolling through the charts it describes.
        stickyHeader(key = "readout") {
            Column(Modifier.fillMaxWidth().background(c.bg).padding(vertical = 4.dp)) {
                series.points.getOrNull(selected)?.let { Readout(it, series.grain, state, onAdd, onEdit) }
            }
        }
        item(key = "duration") {
            Panel("длительность", trailing = "касание — детали") {
                DurationChart(series, state.settings, selected, select)
                Legend(
                    "▮ сон" to c.accent,
                    "┄ цель" to c.second,
                    if (series.grain == Grain.DAY && series.points.size >= 14) "─ среднее за 7д" to c.text else null,
                )
            }
        }
        item(key = "window") {
            Panel("окно сна", trailing = "отбой → подъём") {
                SleepWindowChart(series, state.settings, selected, select)
                Legend(
                    "▮ сон" to c.accent,
                    "▒ желаемое" to c.second,
                    if (series.points.any { it.naps.isNotEmpty() }) "● был дневной сон" to c.info else null,
                )
            }
        }
        item(key = "rating") {
            Panel("самочувствие", trailing = "0..10") {
                RatingChart(series, selected, select)
                Legend("● выспанность" to c.accent, "● сонливость" to c.second)
            }
        }
        item(key = "calendar") {
            Panel("календарь") {
                ChipRow(HeatMetric.entries, metric, { it.label }, { metric = it }, Modifier.fillMaxWidth())
                Spacer(Modifier.height(10.dp))
                Heatmap(
                    days = state.byDate,
                    first = state.days.firstOrNull()?.date,
                    today = state.today,
                    metric = metric,
                    goal = state.settings.goal,
                    selected = heatDay?.let(LocalDate::ofEpochDay),
                    onSelect = { heatDay = it.toEpochDay() },
                )
                HeatLegend(metric)
                val date = heatDay?.let(LocalDate::ofEpochDay)
                if (date != null) {
                    Spacer(Modifier.height(10.dp))
                    val day = state.byDate[date]
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            TText(Fmt.longDate(date) + " ${date.year}", bold = true, size = 12.sp)
                            TText(
                                if (day == null) "нет записи" else {
                                    "${Fmt.duration(day.total)} · R:${day.rested ?: "-"} · S:${day.sleepy ?: "-"}"
                                },
                                color = c.dim,
                                size = 12.sp,
                            )
                        }
                        TermButton(
                            if (day == null) "добавить" else "открыть",
                            { if (day == null) onAdd(date) else onEdit(day.main.id) },
                            size = 12.sp,
                        )
                    }
                }
            }
        }
    }
}

/** Details of the selected column. */
@Composable
private fun Readout(point: Point, grain: Grain, state: ReadyState, onAdd: (LocalDate) -> Unit, onEdit: (String) -> Unit) {
    val c = Term.colors
    val day = if (grain == Grain.DAY) state.byDate[point.from] else null
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 62.dp)
            .background(c.raised, PanelShape)
            .border(1.dp, c.border, PanelShape)
            .testTag("readout")
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            val title = when (grain) {
                Grain.DAY -> "${Fmt.weekday(point.from)} ${Fmt.fullDate(point.from)}"
                Grain.WEEK -> "${Fmt.smartDate(point.from, state.today)} — ${Fmt.smartDate(point.to, state.today)} · ${Fmt.nights(point.nights)}"
                Grain.MONTH -> "${Fmt.month(point.from)} · ${Fmt.nights(point.nights)}"
            }
            TText(title, color = c.dim, size = 11.sp, maxLines = 1)
            val duration = point.duration
            if (duration == null) {
                TText("нет данных", color = c.faint, size = 13.sp)
            } else {
                val window = if (day != null) {
                    "${Fmt.time(day.main.bed)}→${Fmt.time(day.main.wake)}"
                } else {
                    "ø ${Fmt.time(point.bed!!)}→${Fmt.time(point.bed + point.mainDuration!!)}"
                }
                TText("${Fmt.duration(duration)}  $window", color = c.sleepColor(duration, state.settings.goal), bold = true, size = 13.sp, maxLines = 1)
                val rested = point.rested?.let { if (grain == Grain.DAY) it.toInt().toString() else Fmt.number(it) } ?: "-"
                val sleepy = point.sleepy?.let { if (grain == Grain.DAY) it.toInt().toString() else Fmt.number(it) } ?: "-"
                TText("выспанность $rested · сонливость $sleepy", color = c.text, size = 11.sp, maxLines = 1)
            }
        }
        if (grain == Grain.DAY) {
            TermButton(
                if (day == null) "+" else "edit",
                { if (day == null) onAdd(point.from) else onEdit(day.main.id) },
                size = 12.sp,
            )
        }
    }
}

@Composable
private fun Legend(vararg items: Pair<String, androidx.compose.ui.graphics.Color>?) {
    Row(Modifier.padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(14.dp)) {
        items.filterNotNull().forEach { (text, color) -> TText(text, color = color, size = 10.sp, maxLines = 1) }
    }
}

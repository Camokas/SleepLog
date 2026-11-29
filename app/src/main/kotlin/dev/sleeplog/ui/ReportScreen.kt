package dev.sleeplog.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.sleeplog.ReadyState
import dev.sleeplog.core.Bucket
import dev.sleeplog.core.Day
import dev.sleeplog.core.Fmt
import dev.sleeplog.core.MIN_NIGHTS_FOR_STABILITY
import dev.sleeplog.core.PeriodStats
import dev.sleeplog.core.Report
import dev.sleeplog.core.ReportWindow
import dev.sleeplog.core.Slump
import dev.sleeplog.core.bestDurationBucket
import dev.sleeplog.core.clockDiff
import dev.sleeplog.ui.kit.BigText
import dev.sleeplog.ui.kit.BlockBar
import dev.sleeplog.ui.kit.ChipRow
import dev.sleeplog.ui.kit.Panel
import dev.sleeplog.ui.kit.Prompt
import dev.sleeplog.ui.kit.StatLine
import dev.sleeplog.ui.kit.TText
import dev.sleeplog.ui.kit.Term
import dev.sleeplog.ui.kit.TermButton
import kotlin.math.abs
import kotlin.math.roundToInt

private const val SLUMPS_SHORT = 4

@Composable
fun ReportScreen(
    state: ReadyState,
    report: Report?,
    window: ReportWindow,
    onWindow: (ReportWindow) -> Unit,
    onEdit: (String) -> Unit,
) {
    val c = Term.colors
    var allSlumps by rememberSaveable(window) { mutableStateOf(false) }
    ScreenList {
        item(key = "prompt") { Prompt("analyze --sleep", trailing = report?.let { Fmt.nights(it.stats.nights) }) }
        item(key = "window") {
            ChipRow(ReportWindow.entries, window, { it.label }, onWindow, Modifier.fillMaxWidth())
        }
        if (report == null) {
            item(key = "busy") { TText("computing…", color = c.faint) }
            return@ScreenList
        }
        if (report.stats.nights == 0) {
            item(key = "empty") {
                Panel("нет данных") {
                    TText(
                        if (state.days.isEmpty()) "Добавь первую запись — и здесь появится разбор."
                        else "За этот период записей нет. Выбери период побольше.",
                        color = c.dim,
                    )
                }
            }
        } else {
            item(key = "stability") { StabilityPanel(report) }
            item(key = "summary") { Summary(report, state) }
            report.previous?.let { previous ->
                item(key = "trend") { Trend(report.stats, previous, report.window) }
            }
            item(key = "slumps") {
                Slumps(report.slumps, state, allSlumps, { allSlumps = !allSlumps }, onEdit)
            }
            item(key = "factors") { Factors(report) }
            item(key = "weekdays") { Weekdays(report, state.settings.goal) }
        }
        report.records?.let { records ->
            item(key = "records") {
                Panel("рекорды · за всё время") {
                    StatLine("первая запись", Fmt.fullDate(records.first))
                    StatLine("дней в логе", records.nights.toString(), hint = Fmt.records(records.entries))
                    StatLine("проспано всего", "${records.totalMinutes / 60}ч", hint = "≈ ${Fmt.days((records.totalMinutes / 1440).toInt())}")
                    RecordLine("самый долгий сон", records.longest, state, onEdit)
                    RecordLine("самый короткий", records.shortest, state, onEdit)
                    StatLine("лучшая серия в цели", Fmt.nights(records.bestGoalStreak))
                    StatLine("лучшая серия логов", Fmt.days(records.bestLogStreak))
                }
            }
        }
    }
}

@Composable
private fun RecordLine(label: String, day: Day, state: ReadyState, onEdit: (String) -> Unit) {
    StatLine(
        label,
        Fmt.duration(day.total),
        modifier = Modifier.tappable { onEdit(day.main.id) },
        hint = Fmt.smartDate(day.date, state.today),
    )
}

@Composable
private fun StabilityPanel(report: Report) {
    val c = Term.colors
    val stability = report.stats.stability
    Panel("стабильность режима", modifier = Modifier.testTag("stability")) {
        if (stability == null) {
            TText("Нужно минимум ${Fmt.nights(MIN_NIGHTS_FOR_STABILITY)} за период.", color = c.dim)
        } else {
            Row(verticalAlignment = Alignment.CenterVertically) {
                BigText(stability.score.toString(), color = c.score(stability.score), pixel = 10.dp)
                Column(Modifier.weight(1f).padding(start = 14.dp)) {
                    TText("из 100", color = c.faint, size = 11.sp)
                    TText(
                        when {
                            stability.score >= 85 -> "как часы"
                            stability.score >= 70 -> "крепкий режим"
                            stability.score >= 50 -> "режим плавает"
                            else -> "хаос в расписании"
                        },
                        color = c.score(stability.score),
                        bold = true,
                        size = 16.sp,
                    )
                }
            }
            Spacer(Modifier.height(14.dp))
            val s = report.stats
            Component("отбой", stability.bed, s.bed!!.sd)
            Component("подъём", stability.wake, s.wake!!.sd)
            Component("длительность", stability.length, s.sdDuration!!)
            TText(
                "# ±разброс от среднего: до 15м — идеально, от 2ч — ноль",
                color = c.faint,
                size = 11.sp,
                modifier = Modifier.padding(top = 6.dp),
            )
        }
        report.regularity?.let {
            Spacer(Modifier.height(10.dp))
            StatLine("индекс регулярности", "$it/100", valueColor = c.score(it))
            TText("# совпадение соседних суток поминутно (SRI)", color = c.faint, size = 11.sp)
        }
        report.jetlag?.let {
            Spacer(Modifier.height(10.dp))
            StatLine(
                "социальный джетлаг",
                Fmt.duration(abs(it)),
                valueColor = if (abs(it) < 60) c.ok else if (abs(it) < 120) c.warn else c.err,
            )
            TText(
                "# в выходные середина сна " + (if (it >= 0) "позже" else "раньше") + ", чем в будни",
                color = c.faint,
                size = 11.sp,
            )
        }
    }
}

@Composable
private fun Component(label: String, score: Int, sd: Int) {
    val c = Term.colors
    Row(Modifier.padding(vertical = 3.dp), verticalAlignment = Alignment.CenterVertically) {
        TText(label, color = c.dim, size = 12.sp, modifier = Modifier.width(104.dp), maxLines = 1)
        BlockBar(score / 100f, Modifier.weight(1f), color = c.score(score), height = 10.dp)
        TText("±${Fmt.duration(sd)}", size = 12.sp, modifier = Modifier.width(72.dp), align = TextAlign.End, maxLines = 1)
    }
}

@Composable
private fun Summary(report: Report, state: ReadyState) {
    val c = Term.colors
    val s = report.stats
    val settings = state.settings
    val avg = s.avgDuration!!
    Panel("сводка", trailing = Fmt.nights(s.nights)) {
        StatLine("средний сон", Fmt.duration(avg), valueColor = c.sleepColor(avg, settings.goal), hint = Fmt.delta(avg - settings.goal))
        s.bed?.let {
            StatLine("средний отбой", Fmt.time(it.mean), hint = "цель ${Fmt.time(settings.targetBed)}")
        }
        s.wake?.let {
            StatLine("средний подъём", Fmt.time(it.mean), hint = "цель ${Fmt.time(settings.targetWake)}")
        }
        StatLine("выспанность", s.avgRested?.let { Fmt.number(it) } ?: "--", valueColor = c.accent)
        StatLine("сонливость днём", s.avgSleepy?.let { Fmt.number(it) } ?: "--", valueColor = c.second)
        StatLine("долг сна (14д)", Fmt.duration(report.debt))
        Spacer(Modifier.height(10.dp))
        Share("ночей в цели", s.goalRate)
        Share("отбой вовремя", s.bedOnTime)
        Share("подъём вовремя", s.wakeOnTime)
        TText("# «вовремя» — не дальше 30м от желаемого", color = c.faint, size = 11.sp, modifier = Modifier.padding(top = 6.dp))
    }
}

@Composable
private fun Share(label: String, value: Double?) {
    val c = Term.colors
    Row(Modifier.padding(vertical = 3.dp), verticalAlignment = Alignment.CenterVertically) {
        TText(label, color = c.dim, size = 12.sp, modifier = Modifier.width(120.dp), maxLines = 1)
        BlockBar((value ?: 0.0).toFloat(), Modifier.weight(1f), height = 10.dp)
        TText(value?.let { Fmt.percent(it) } ?: "--", size = 12.sp, bold = true, modifier = Modifier.width(48.dp), align = TextAlign.End, maxLines = 1)
    }
}

@Composable
private fun Trend(now: PeriodStats, before: PeriodStats, window: ReportWindow) {
    val c = Term.colors
    Panel("динамика", trailing = "к прошлым ${window.label}") {
        TrendLine(
            "средний сон",
            diff = (now.avgDuration!! - before.avgDuration!!).toDouble(),
            text = Fmt.delta(now.avgDuration - before.avgDuration),
            threshold = 10.0,
        )
        val stabilityNow = now.stability?.score
        val stabilityBefore = before.stability?.score
        if (stabilityNow != null && stabilityBefore != null) {
            val d = stabilityNow - stabilityBefore
            TrendLine("стабильность", d.toDouble(), if (d > 0) "+$d" else d.toString(), 3.0)
        }
        if (now.avgRested != null && before.avgRested != null) {
            val d = now.avgRested - before.avgRested
            TrendLine("выспанность", d, Fmt.signed(d), 0.3)
        }
        if (now.avgSleepy != null && before.avgSleepy != null) {
            val d = now.avgSleepy - before.avgSleepy
            TrendLine("сонливость", d, Fmt.signed(d), 0.3, lowerIsBetter = true)
        }
        if (now.bed != null && before.bed != null) {
            val d = clockDiff(now.bed.mean, before.bed.mean)
            StatLine("отбой сместился", if (abs(d) < 5) "на месте" else if (d > 0) "позже на ${Fmt.duration(d)}" else "раньше на ${Fmt.duration(-d)}")
        }
        TText("# в прошлом периоде: ${Fmt.nights(before.nights)}", color = c.faint, size = 11.sp, modifier = Modifier.padding(top = 6.dp))
    }
}

@Composable
private fun TrendLine(label: String, diff: Double, text: String, threshold: Double, lowerIsBetter: Boolean = false) {
    val c = Term.colors
    val flat = abs(diff) < threshold
    val good = if (lowerIsBetter) diff < 0 else diff > 0
    val color: Color = if (flat) c.dim else if (good) c.ok else c.warn
    val arrow = if (flat) "=" else if (diff > 0) "▲" else "▼"
    StatLine(label, "$arrow $text", valueColor = color)
}

@Composable
private fun Slumps(
    slumps: List<Slump>,
    state: ReadyState,
    showAll: Boolean,
    onToggle: () -> Unit,
    onEdit: (String) -> Unit,
) {
    val c = Term.colors
    Panel("периоды провалов", trailing = slumps.size.toString(), modifier = Modifier.testTag("slumps")) {
        TText(
            "# 2+ ночи подряд: сон на час короче цели или выспанность ≤4",
            color = c.faint,
            size = 11.sp,
        )
        Spacer(Modifier.height(8.dp))
        if (slumps.isEmpty()) {
            TText("[ok] провалов за период не найдено", color = c.ok)
        } else {
            val shown = if (showAll) slumps.take(100) else slumps.take(SLUMPS_SHORT)
            shown.forEach { slump ->
                val severity = when {
                    slump.deficit >= 6 * 60 || slump.nights >= 5 -> c.err
                    else -> c.warn
                }
                Column(
                    Modifier
                        .fillMaxWidth()
                        .tappable { state.byDate[slump.from]?.let { onEdit(it.main.id) } }
                        .padding(vertical = 5.dp),
                ) {
                    Row {
                        TText("▼ ", color = severity, size = 12.sp)
                        TText(
                            "${Fmt.smartDate(slump.from, state.today)} — ${Fmt.smartDate(slump.to, state.today)}",
                            bold = true,
                            size = 12.sp,
                            modifier = Modifier.weight(1f),
                        )
                        TText(Fmt.nights(slump.nights), color = severity, size = 12.sp)
                    }
                    val rested = slump.avgRested?.let { " · выспанность ${Fmt.number(it)}" } ?: ""
                    val deficit = if (slump.deficit > 0) " · долг ${Fmt.duration(slump.deficit)}" else ""
                    TText("  в среднем ${Fmt.duration(slump.avgDuration)}$rested$deficit", color = c.dim, size = 11.sp)
                }
            }
            if (slumps.size > SLUMPS_SHORT) {
                Spacer(Modifier.height(6.dp))
                TermButton(
                    if (showAll) "свернуть" else "показать ещё ${(slumps.size - SLUMPS_SHORT).coerceAtMost(100 - SLUMPS_SHORT)}",
                    onToggle,
                    Modifier.fillMaxWidth(),
                    size = 12.sp,
                )
            }
        }
    }
}

@Composable
private fun Factors(report: Report) {
    val c = Term.colors
    Panel("что влияет на самочувствие") {
        val rated = report.durationBuckets.sumOf { it.nights }
        if (rated == 0) {
            TText("Ставь оценки в записях — здесь появятся закономерности.", color = c.dim)
            return@Panel
        }
        TText("по длительности сна", bold = true, size = 12.sp)
        Buckets(report.durationBuckets)
        Spacer(Modifier.height(12.dp))
        TText("по времени отбоя", bold = true, size = 12.sp)
        Buckets(report.bedtimeBuckets)
        Row(Modifier.padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            TText("▮ выспанность", color = c.accent, size = 10.sp)
            TText("▮ сонливость", color = c.second, size = 10.sp)
        }
        Spacer(Modifier.height(10.dp))
        bestDurationBucket(report.durationBuckets)?.let {
            TText("> лучшее самочувствие после сна ${it.label}", color = c.ok, size = 12.sp)
        }
        Correlation("длительность ↔ выспанность", report.corrDurationRested, positiveIsGood = true)
        Correlation("длительность ↔ сонливость", report.corrDurationSleepy, positiveIsGood = false)
        if (report.corrDurationRested == null && report.corrDurationSleepy == null) {
            TText("# для корреляций нужно 7+ разных ночей с оценками", color = c.faint, size = 11.sp)
        }
    }
}

@Composable
private fun Correlation(label: String, r: Double?, positiveIsGood: Boolean) {
    if (r == null) return
    val c = Term.colors
    val strength = when {
        abs(r) < 0.2 -> "связи не видно"
        abs(r) < 0.4 -> "слабая связь"
        abs(r) < 0.65 -> "заметная связь"
        else -> "сильная связь"
    }
    val expected = if (positiveIsGood) r > 0 else r < 0
    val meaning = if (abs(r) < 0.2) "" else if (positiveIsGood) {
        if (expected) ": дольше спишь — бодрее" else ": дольше спишь — менее бодро"
    } else {
        if (expected) ": дольше спишь — меньше клонит" else ": дольше спишь — сильнее клонит"
    }
    Spacer(Modifier.height(6.dp))
    StatLine(label, "r=${if (r < 0) "−" else "+"}${((abs(r) * 100).roundToInt() / 100.0)}")
    TText("# $strength$meaning", color = c.faint, size = 11.sp)
}

@Composable
private fun Buckets(buckets: List<Bucket>) {
    val c = Term.colors
    buckets.forEach { bucket ->
        Row(Modifier.padding(vertical = 3.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.width(100.dp)) {
                TText(bucket.label, color = if (bucket.nights == 0) c.faint else c.dim, size = 11.sp, maxLines = 1)
                TText("n=${bucket.nights}", color = c.faint, size = 9.sp)
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                BlockBar(((bucket.rested ?: 0.0) / 10).toFloat(), Modifier.fillMaxWidth(), color = c.accent, height = 7.dp, cell = 10.dp)
                BlockBar(((bucket.sleepy ?: 0.0) / 10).toFloat(), Modifier.fillMaxWidth(), color = c.second, height = 7.dp, cell = 10.dp)
            }
            Column(Modifier.width(34.dp), horizontalAlignment = Alignment.End) {
                TText(bucket.rested?.let { Fmt.number(it) } ?: "-", color = c.accent, size = 10.sp)
                TText(bucket.sleepy?.let { Fmt.number(it) } ?: "-", color = c.second, size = 10.sp)
            }
        }
    }
}

@Composable
private fun Weekdays(report: Report, goal: Int) {
    val c = Term.colors
    Panel("по дням недели", trailing = "день подъёма") {
        val top = maxOf(goal, report.weekdays.maxOf { it.avgDuration ?: 0 }).toFloat()
        report.weekdays.forEach { day ->
            Row(Modifier.padding(vertical = 3.dp), verticalAlignment = Alignment.CenterVertically) {
                TText(
                    Fmt.weekdayByIndex(day.index),
                    color = if (day.index >= 5) c.second else c.dim,
                    size = 12.sp,
                    modifier = Modifier.width(28.dp),
                )
                val average = day.avgDuration
                BlockBar(
                    (average ?: 0) / top,
                    Modifier.weight(1f),
                    color = average?.let { c.sleepColor(it, goal) } ?: c.faint,
                    height = 10.dp,
                )
                TText(
                    average?.let { Fmt.duration(it) } ?: "--",
                    size = 12.sp,
                    modifier = Modifier.width(66.dp),
                    align = TextAlign.End,
                    maxLines = 1,
                )
                TText(
                    day.avgRested?.let { Fmt.number(it) } ?: "-",
                    color = c.accent,
                    size = 11.sp,
                    modifier = Modifier.width(32.dp),
                    align = TextAlign.End,
                )
            }
        }
    }
}

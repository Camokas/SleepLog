package dev.sleeplog.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.sleeplog.ReadyState
import dev.sleeplog.core.Day
import dev.sleeplog.core.Fmt
import dev.sleeplog.core.GOAL_TOLERANCE
import dev.sleeplog.core.HomeSummary
import dev.sleeplog.core.MIN_NIGHTS_FOR_STABILITY
import dev.sleeplog.core.SleepEntry
import dev.sleeplog.core.clockDiff
import dev.sleeplog.update.Release
import dev.sleeplog.ui.kit.BigDuration
import dev.sleeplog.ui.kit.BlockBar
import dev.sleeplog.ui.kit.ButtonKind
import dev.sleeplog.ui.kit.Panel
import dev.sleeplog.ui.kit.Prompt
import dev.sleeplog.ui.kit.RatingBar
import dev.sleeplog.ui.kit.StatLine
import dev.sleeplog.ui.kit.TText
import dev.sleeplog.ui.kit.Term
import dev.sleeplog.ui.kit.TermButton
import dev.sleeplog.ui.kit.rememberGrow
import java.time.LocalDate
import kotlin.math.abs
import kotlin.math.max

@Composable
fun HomeScreen(
    state: ReadyState,
    onAdd: (LocalDate) -> Unit,
    onEdit: (String) -> Unit,
    onSleepy: (SleepEntry, Int) -> Unit,
    onDismissNotice: () -> Unit,
    onOpenPlot: () -> Unit,
    onOpenReport: () -> Unit,
    /** A newer version to announce, if any. */
    update: Release?,
    onUpdateDetails: () -> Unit,
    onHideUpdate: () -> Unit,
    /** Synchronisation is waiting for the user. */
    syncAttention: String?,
    onOpenSync: () -> Unit,
) {
    val c = Term.colors
    val home = state.home
    ScreenList {
        item(key = "prompt") {
            Prompt("sleeplog status", trailing = Fmt.dayMonth(state.today))
        }
        state.data.notice?.let { notice ->
            item(key = "notice") {
                Panel("внимание", borderColor = c.warn) {
                    TText(notice, color = c.warn, size = 13.sp)
                    Spacer(Modifier.height(10.dp))
                    TermButton("понятно", onDismissNotice, Modifier.fillMaxWidth())
                }
            }
        }
        if (syncAttention != null) {
            item(key = "sync-attention") {
                Panel("sync", borderColor = c.warn, modifier = Modifier.testTag("sync-attention"), onClick = onOpenSync) {
                    TText("[warn] $syncAttention", color = c.warn, size = 13.sp)
                    TText("нажми, чтобы открыть cfg", color = c.faint, size = 11.sp)
                }
            }
        }
        if (update != null) {
            item(key = "update") { UpdateNotice(update, onUpdateDetails, onHideUpdate) }
        }
        val last = home.last
        if (last == null) {
            item(key = "welcome") { Welcome(state) }
        } else {
            item(key = "last") { LastNight(last, state, onEdit) }
            home.askSleepy?.let { entry ->
                item(key = "ask-${entry.id}") { SleepinessPrompt(entry, state.today, onSleepy) }
            }
            if (home.insights.isNotEmpty()) {
                item(key = "insights") { Diagnostics(home, onOpenReport) }
            }
            item(key = "week") { Week(state) }
            item(key = "spark") { Spark(home, state.settings.goal, onOpenPlot) }
            if (home.missing.isNotEmpty()) {
                item(key = "missing") { Missing(home.missing, state.today, onAdd) }
            }
        }
    }
}

private const val MOON = """        .            *
   *        _.._        .
          .' .-'`    z
         /  /      Z
         |  |    z
         \  \         .
     .    '._'-._
              ```    *     """

@Composable
private fun Welcome(state: ReadyState) {
    val c = Term.colors
    Panel("readme") {
        TText(MOON, color = c.accent, size = 12.sp, modifier = Modifier.align(Alignment.CenterHorizontally))
        Spacer(Modifier.height(12.dp))
        TText("Лог пуст.", bold = true, size = 16.sp)
        Spacer(Modifier.height(6.dp))
        TText(
            "После сна жми «+ new log»: во сколько отбой, во сколько подъём и как самочувствие. " +
                "Графики и статистика появятся сами.",
            color = c.dim,
        )
        Spacer(Modifier.height(10.dp))
        TText(
            "# цель: ${Fmt.time(state.settings.targetBed)} → ${Fmt.time(state.settings.targetWake)} " +
                "(${Fmt.duration(state.settings.goal)}), меняется в cfg",
            color = c.faint,
            size = 12.sp,
        )
        TText("# уже есть файл сохранения? cfg → import", color = c.faint, size = 12.sp)
    }
}

@Composable
private fun LastNight(day: Day, state: ReadyState, onEdit: (String) -> Unit) {
    val c = Term.colors
    val goal = state.settings.goal
    val main = day.main
    val color = c.sleepColor(day.total, goal)
    val relative = Fmt.relativeDay(day.date, state.today)
    Panel(
        title = if (relative == "сегодня") "эта ночь" else "последняя запись · ${relative ?: Fmt.smartDate(day.date, state.today)}",
        trailing = "изменить",
        modifier = Modifier.testTag("last-night"),
        onClick = { onEdit(main.id) },
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            BigDuration(day.total, color = color, pixel = 10.dp)
            Column(Modifier.weight(1f).padding(start = 8.dp), horizontalAlignment = Alignment.End) {
                TText(Fmt.percent(day.total.toDouble() / goal), color = color, bold = true, size = 22.sp, maxLines = 1)
                TText("цели ${Fmt.duration(goal)}", color = c.faint, size = 11.sp, maxLines = 1)
                TText(Fmt.delta(day.total - goal), color = c.dim, size = 13.sp, maxLines = 1)
            }
        }
        Spacer(Modifier.height(12.dp))
        BlockBar(day.total.toFloat() / goal, Modifier.fillMaxWidth(), color = color)
        Spacer(Modifier.height(12.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            TText("${Fmt.time(main.bed)} → ${Fmt.time(main.wake)}", bold = true, size = 18.sp, modifier = Modifier.weight(1f))
            if (day.naps > 0) TText("+ ещё ${Fmt.duration(day.naps)}", color = c.dim, size = 12.sp)
        }
        val bedLate = clockDiff(main.bed, state.settings.targetBed)
        val wakeLate = clockDiff(main.wake, state.settings.targetWake)
        TText(
            "отбой ${scheduleWord(bedLate)} · подъём ${scheduleWord(wakeLate)}",
            color = c.faint,
            size = 11.sp,
        )
        Spacer(Modifier.height(10.dp))
        Meter("выспанность", day.rested, c.accent)
        Meter("сонливость", day.sleepy, c.second)
        if (main.note.isNotEmpty()) {
            Spacer(Modifier.height(6.dp))
            TText("# ${main.note}", color = c.dim, size = 12.sp, maxLines = 2)
        }
    }
}

private fun scheduleWord(late: Int): String = when {
    abs(late) <= 10 -> "по плану"
    late > 0 -> "+${Fmt.duration(late)}"
    else -> Fmt.duration(late)
}

@Composable
private fun Meter(label: String, value: Int?, color: androidx.compose.ui.graphics.Color) {
    Row(Modifier.padding(vertical = 3.dp), verticalAlignment = Alignment.CenterVertically) {
        TText(label, color = Term.colors.dim, size = 12.sp, modifier = Modifier.width(100.dp), maxLines = 1)
        BlockBar((value ?: 0) / 10f, Modifier.weight(1f), color = color, height = 10.dp, cell = 14.dp)
        TText(
            value?.let { "$it/10" } ?: "--",
            bold = true,
            size = 12.sp,
            color = if (value == null) Term.colors.faint else Term.colors.text,
            modifier = Modifier.width(48.dp),
            align = TextAlign.End,
        )
    }
}

@Composable
private fun SleepinessPrompt(entry: SleepEntry, today: LocalDate, onSleepy: (SleepEntry, Int) -> Unit) {
    val c = Term.colors
    var value by remember(entry.id) { mutableIntStateOf(-1) }
    val day = Fmt.relativeDay(entry.date, today) ?: Fmt.dayMonth(entry.date)
    Panel("input required", borderColor = c.second.copy(alpha = 0.7f)) {
        TText("Насколько хотелось спать днём ($day)?", size = 13.sp)
        Spacer(Modifier.height(10.dp))
        RatingBar(
            value = value.takeIf { it >= 0 },
            onChange = { value = it },
            onFinished = { onSleepy(entry, it) },
            description = "сонливость сейчас",
            color = c.second,
        )
        Row(Modifier.padding(top = 4.dp)) {
            TText("0 — совсем нет", color = c.faint, size = 11.sp, modifier = Modifier.weight(1f))
            TText("10 — засыпание на ходу", color = c.faint, size = 11.sp)
        }
    }
}

@Composable
private fun Diagnostics(home: HomeSummary, onOpenReport: () -> Unit) {
    val c = Term.colors
    Panel("diagnostics", trailing = "analyze →", onClick = onOpenReport) {
        home.insights.forEach { insight ->
            Row(Modifier.padding(vertical = 3.dp)) {
                TText(
                    "[${insight.level.tag}]",
                    color = c.level(insight.level),
                    bold = true,
                    size = 12.sp,
                    modifier = Modifier.width(56.dp),
                    maxLines = 1,
                )
                TText(insight.text, size = 12.sp, modifier = Modifier.weight(1f))
            }
        }
    }
}

@Composable
private fun Week(state: ReadyState) {
    val c = Term.colors
    val home = state.home
    val week = home.week
    val settings = state.settings
    Panel("за 7 дней", trailing = if (week.nights > 0) "${week.nights}/7 в логе" else null) {
        if (week.nights == 0) {
            TText("За последнюю неделю записей нет.", color = c.dim)
        } else {
            val avg = week.avgDuration!!
            StatLine(
                "средний сон",
                Fmt.duration(avg),
                valueColor = c.sleepColor(avg, settings.goal),
                hint = Fmt.delta(avg - settings.goal),
            )
            week.bed?.let { StatLine("средний отбой", Fmt.time(it.mean), hint = "±${Fmt.duration(it.sd)}") }
            week.wake?.let { StatLine("средний подъём", Fmt.time(it.mean), hint = "±${Fmt.duration(it.sd)}") }
            StatLine("выспанность", week.avgRested?.let { Fmt.number(it) } ?: "--", valueColor = c.accent)
            StatLine("сонливость днём", week.avgSleepy?.let { Fmt.number(it) } ?: "--", valueColor = c.second)
        }
        Spacer(Modifier.height(6.dp))
        StatLine(
            "долг сна (14д)",
            if (home.debtNights == 0) "--" else Fmt.duration(home.debt),
            valueColor = when {
                home.debtNights == 0 -> c.faint
                home.debt < 120 -> c.ok
                home.debt < 600 -> c.warn
                else -> c.err
            },
        )
        StatLine(
            "серия в цели",
            Fmt.nights(home.streaks.currentGoal),
            hint = "рекорд ${home.streaks.bestGoal}",
        )
        Spacer(Modifier.height(10.dp))
        val stability = home.stability
        Row(verticalAlignment = Alignment.CenterVertically) {
            TText("стабильность", color = c.dim, modifier = Modifier.weight(1f))
            TText(
                stability?.let { "${it.score}/100" } ?: "нужно $MIN_NIGHTS_FOR_STABILITY+ ночи",
                color = stability?.let { c.score(it.score) } ?: c.faint,
                bold = stability != null,
            )
        }
        if (stability != null) {
            Spacer(Modifier.height(6.dp))
            BlockBar(stability.score / 100f, Modifier.fillMaxWidth(), color = c.score(stability.score))
        }
    }
}

/** Fourteen little bars: the last two weeks at a glance. */
@Composable
private fun Spark(home: HomeSummary, goal: Int, onOpenPlot: () -> Unit) {
    val c = Term.colors
    val grow = rememberGrow(home.spark)
    Panel("14 дней", trailing = "plot →", onClick = onOpenPlot) {
        val top = max(goal * 1.25f, (home.spark.maxOfOrNull { it ?: 0 } ?: 0).toFloat())
        Canvas(Modifier.fillMaxWidth().height(72.dp)) {
            val slot = size.width / home.spark.size
            val width = slot * 0.68f
            home.spark.forEachIndexed { i, total ->
                val x = i * slot + (slot - width) / 2
                if (total == null) {
                    drawRect(c.border, Offset(x, size.height - 3.dp.toPx()), Size(width, 3.dp.toPx()))
                } else {
                    val h = size.height * total / top * grow
                    drawRect(c.sleepColor(total, goal), Offset(x, size.height - h), Size(width, h))
                }
            }
            val y = size.height - size.height * (goal - GOAL_TOLERANCE) / top
            drawLine(
                c.text.copy(alpha = 0.5f),
                Offset(0f, y),
                Offset(size.width, y),
                strokeWidth = 1.dp.toPx(),
                pathEffect = PathEffect.dashPathEffect(floatArrayOf(4.dp.toPx(), 4.dp.toPx())),
            )
        }
        Row(Modifier.padding(top = 4.dp)) {
            home.spark.indices.forEach { i ->
                val date = home.today.minusDays((home.spark.size - 1 - i).toLong())
                TText(
                    Fmt.weekday(date).take(1),
                    color = if (date.dayOfWeek.value >= 6) c.second else c.faint,
                    size = 10.sp,
                    align = TextAlign.Center,
                    modifier = Modifier.weight(1f),
                )
            }
        }
        TText("пунктир — нижняя граница цели", color = c.faint, size = 11.sp, modifier = Modifier.padding(top = 4.dp))
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Missing(missing: List<LocalDate>, today: LocalDate, onAdd: (LocalDate) -> Unit) {
    Panel("пропуски за неделю") {
        TText("Дни без записи — нажми, чтобы добавить:", color = Term.colors.dim, size = 12.sp)
        Spacer(Modifier.height(8.dp))
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            missing.forEach { date ->
                TermButton(
                    "+ " + (Fmt.relativeDay(date, today) ?: "${Fmt.weekday(date)} ${Fmt.dayMonth(date)}"),
                    { onAdd(date) },
                    kind = ButtonKind.NORMAL,
                    size = 12.sp,
                )
            }
        }
    }
}

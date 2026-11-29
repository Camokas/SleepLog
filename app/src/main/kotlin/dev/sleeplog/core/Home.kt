package dev.sleeplog.core

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlin.math.abs
import kotlin.math.roundToInt

enum class Level(val tag: String) { OK("ok"), INFO("info"), WARN("warn"), ERR("err!") }

data class Insight(val level: Level, val text: String)

data class HomeSummary(
    val today: LocalDate,
    val last: Day?,
    val week: PeriodStats,
    /** Stability over the last 14 days. */
    val stability: Stability?,
    val debt: Int,
    val debtNights: Int,
    val streaks: Streaks,
    /** Total sleep for each of the last 14 calendar days, oldest first; null = not logged. */
    val spark: List<Int?>,
    /** Recent dates without a log (only after the very first record), newest first. */
    val missing: List<LocalDate>,
    /** Entry whose daytime sleepiness is still unknown and worth asking about. */
    val askSleepy: SleepEntry?,
    val insights: List<Insight>,
)

private const val SPARK_DAYS = 14
private const val MISSING_LOOKBACK = 7

fun buildHome(
    days: List<Day>,
    settings: Settings,
    today: LocalDate,
    hourNow: Int,
    lastExportAt: Long?,
): HomeSummary {
    val goal = settings.goal
    val past = days.between(LocalDate.of(1970, 1, 1), today)
    val last = past.lastOrNull()
    val week = past.between(today.minusDays(6), today)
    val fortnight = past.between(today.minusDays(13), today)
    val weekStats = periodStats(week, settings)
    val fortnightStats = periodStats(fortnight, settings)
    val streak = streaks(past, goal, today)
    val debt = sleepDebt(fortnight, goal)

    val byDate = fortnight.associateBy { it.date }
    val spark = (SPARK_DAYS - 1 downTo 0).map { byDate[today.minusDays(it.toLong())]?.total }

    val first = past.firstOrNull()?.date
    val missing = if (first == null) emptyList() else {
        (0 until MISSING_LOOKBACK).map { today.minusDays(it.toLong()) }
            .filter { it > first && byDate[it] == null }
    }

    // Sleepiness can only be judged after living through some of the day.
    val askSleepy = last?.takeIf {
        it.sleepy == null && ((it.date == today && hourNow >= 14) || it.date == today.minusDays(1))
    }?.main

    return HomeSummary(
        today = today,
        last = last,
        week = weekStats,
        stability = fortnightStats.stability,
        debt = debt,
        debtNights = fortnight.size,
        streaks = streak,
        spark = spark,
        missing = missing,
        askSleepy = askSleepy,
        insights = insights(past, settings, today, weekStats, fortnightStats, debt, streak, lastExportAt),
    )
}

/** Short "compiler diagnostics" about recent sleep, most important first. */
private fun insights(
    days: List<Day>,
    settings: Settings,
    today: LocalDate,
    week: PeriodStats,
    fortnight: PeriodStats,
    debt: Int,
    streak: Streaks,
    lastExportAt: Long?,
): List<Insight> {
    if (days.isEmpty()) return emptyList()
    val goal = settings.goal
    val out = ArrayList<Insight>()

    // Consecutive short nights ending now.
    var shortRun = 0
    var expected = days.last().date
    if (today.toEpochDay() - expected.toEpochDay() <= 1) {
        for (i in days.indices.reversed()) {
            val d = days[i]
            if (d.date != expected || d.total > goal - 60) break
            shortRun++
            expected = expected.minusDays(1)
        }
    }
    if (shortRun >= 3) {
        out.add(Insight(Level.ERR, "${Fmt.nights(shortRun)} подряд с недосыпом от часа. Организм просит выходной"))
    } else if (shortRun == 2) {
        out.add(Insight(Level.WARN, "две короткие ночи подряд — сегодня лучше лечь пораньше"))
    }

    if (debt >= 5 * 60) {
        out.add(Insight(if (debt >= 10 * 60) Level.ERR else Level.WARN, "долг сна за 14 дней: ${Fmt.duration(debt)}"))
    }

    val bed = week.bed
    if (bed != null && week.nights >= 3) {
        val late = clockDiff(bed.mean, settings.targetBed)
        if (late >= 40) out.add(Insight(Level.WARN, "отбой в среднем на ${Fmt.duration(late)} позже цели"))
        if (bed.sd >= 60) out.add(Insight(Level.WARN, "отбой скачет: ±${Fmt.duration(bed.sd)} за неделю"))
    }
    val wake = week.wake
    if (wake != null && week.nights >= 3 && wake.sd >= 75) {
        out.add(Insight(Level.WARN, "подъём плавает: ±${Fmt.duration(wake.sd)} за неделю"))
    }

    val recent = days.between(today.minusDays(27), today)
    socialJetlag(recent)?.let {
        if (abs(it) >= 60) {
            val dir = if (it > 0) "позже" else "раньше"
            out.add(Insight(Level.WARN, "социальный джетлаг: в выходные сон сдвинут на ${Fmt.duration(abs(it))} $dir"))
        }
    }

    // Is it getting better or worse compared with the previous week?
    val previousWeek = days.between(today.minusDays(13), today.minusDays(7))
    if (previousWeek.size >= 3 && week.nights >= 3) {
        val diff = week.avgDuration!! - previousWeek.map { it.total }.average().roundToInt()
        if (diff >= 30) out.add(Insight(Level.OK, "эта неделя: ${Fmt.delta(diff)} сна за ночь к прошлой"))
        if (diff <= -30) out.add(Insight(Level.INFO, "эта неделя: ${Fmt.delta(diff)} сна за ночь к прошлой"))
    }

    if (streak.currentGoal >= 3) {
        out.add(Insight(Level.OK, "серия: ${Fmt.nights(streak.currentGoal)} подряд в цели"))
    }
    val score = fortnight.stability?.score
    if (score != null && score >= 80 && fortnight.nights >= 7) {
        out.add(Insight(Level.OK, "режим стабилен ($score/100) — так держать"))
    }

    bestDurationBucket(byDuration(days.between(today.minusDays(89), today)))?.let {
        out.add(Insight(Level.INFO, "лучшее самочувствие после сна ${it.label} (выспанность ${Fmt.number(it.rested!!)})"))
    }

    if (days.size >= 14) {
        val exportAge = lastExportAt?.let {
            val date = Instant.ofEpochMilli(it).atZone(ZoneId.systemDefault()).toLocalDate()
            (today.toEpochDay() - date.toEpochDay()).toInt()
        }
        if (exportAge == null) {
            out.add(Insight(Level.INFO, "файл сохранения ещё не экспортирован → cfg → export"))
        } else if (exportAge >= 30) {
            out.add(Insight(Level.INFO, "последний export был ${Fmt.days(exportAge)} назад"))
        }
    }

    if (out.isEmpty()) {
        out.add(
            if (days.size < MIN_NIGHTS_FOR_STABILITY) {
                Insight(Level.INFO, "ещё ${Fmt.nights(MIN_NIGHTS_FOR_STABILITY - days.size)} — и появится оценка стабильности")
            } else Insight(Level.OK, "0 errors, 0 warnings. Всё спокойно"),
        )
    }
    return out.sortedBy {
        when (it.level) {
            Level.ERR -> 0
            Level.WARN -> 1
            Level.OK -> 2
            Level.INFO -> 3
        }
    }.take(5)
}

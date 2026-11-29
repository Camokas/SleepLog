package dev.sleeplog.core

import java.time.DayOfWeek
import java.time.LocalDate
import java.time.temporal.ChronoUnit
import java.time.temporal.TemporalAdjusters
import kotlin.math.roundToInt

enum class PlotPeriod(val label: String, val days: Int?) {
    WEEK("7д", 7),
    MONTH("30д", 30),
    QUARTER("90д", 90),
    YEAR("год", 365),
    ALL("всё", null),
}

enum class Grain(val label: String) { DAY("по дням"), WEEK("по неделям"), MONTH("по месяцам") }

/** One column of a chart: a day, a week or a month. */
data class Point(
    val from: LocalDate,
    val to: LocalDate,
    /** Number of logged days inside. Zero means a gap. */
    val nights: Int,
    /** Average total sleep per logged day. */
    val duration: Int?,
    /** Average bedtime, as a wall-clock minute. */
    val bed: Int?,
    /** Average length of the main sleep. */
    val mainDuration: Int?,
    val rested: Double?,
    val sleepy: Double?,
    /** Naps of a single day: (bed, duration). Only filled for daily points. */
    val naps: List<Pair<Int, Int>> = emptyList(),
)

data class Series(val from: LocalDate, val to: LocalDate, val grain: Grain, val points: List<Point>) {
    val isEmpty: Boolean get() = points.all { it.nights == 0 }
}

/** How many whole periods can be scrolled back from today. */
fun maxPage(days: List<Day>, period: PlotPeriod, today: LocalDate): Int {
    val length = period.days ?: return 0
    val first = days.firstOrNull()?.date ?: return 0
    val span = ChronoUnit.DAYS.between(first, today)
    return if (span < 0) 0 else (span / length).toInt()
}

/** [page] 0 ends today, 1 is the period before it, and so on. */
fun buildSeries(days: List<Day>, period: PlotPeriod, today: LocalDate, page: Int): Series {
    val length = period.days
    val from: LocalDate
    val to: LocalDate
    if (length == null) {
        val first = days.firstOrNull()?.date ?: today
        val last = days.lastOrNull()?.date ?: today
        to = maxOf(last, today)
        // Keep at least a week on screen so a brand new log does not look odd.
        from = minOf(first, to.minusDays(6))
    } else {
        to = today.minusDays(page.toLong() * length)
        from = to.minusDays(length - 1L)
    }
    val span = ChronoUnit.DAYS.between(from, to) + 1
    val grain = when {
        span <= 100 -> Grain.DAY
        span <= 800 -> Grain.WEEK
        else -> Grain.MONTH
    }
    val inside = days.between(from, to)
    val points = ArrayList<Point>()
    var cursor = when (grain) {
        Grain.DAY -> from
        Grain.WEEK -> from.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))
        Grain.MONTH -> from.withDayOfMonth(1)
    }
    var index = 0
    while (cursor <= to) {
        val next = when (grain) {
            Grain.DAY -> cursor.plusDays(1)
            Grain.WEEK -> cursor.plusWeeks(1)
            Grain.MONTH -> cursor.plusMonths(1)
        }
        val start = index
        while (index < inside.size && inside[index].date < next) index++
        points.add(point(maxOf(cursor, from), minOf(next.minusDays(1), to), inside.subList(start, index), grain))
        cursor = next
    }
    return Series(from, to, grain, points)
}

private fun point(from: LocalDate, to: LocalDate, group: List<Day>, grain: Grain): Point {
    if (group.isEmpty()) return Point(from, to, 0, null, null, null, null, null)
    val rested = group.mapNotNull { it.rested }
    val sleepy = group.mapNotNull { it.sleepy }
    val naps = if (grain == Grain.DAY) {
        val day = group.first()
        day.entries.filter { it.id != day.main.id }.map { it.bed to it.duration }
    } else emptyList()
    return Point(
        from = from,
        to = to,
        nights = group.size,
        duration = group.map { it.total }.average().roundToInt(),
        bed = clockStat(group.map { it.main.bed })!!.mean,
        mainDuration = group.map { it.main.duration }.average().roundToInt(),
        rested = if (rested.isEmpty()) null else rested.average(),
        sleepy = if (sleepy.isEmpty()) null else sleepy.average(),
        naps = naps,
    )
}

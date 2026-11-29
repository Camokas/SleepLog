package dev.sleeplog.core

import java.time.LocalDate
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** A run of at least two bad nights in a row. */
data class Slump(
    val from: LocalDate,
    val to: LocalDate,
    val nights: Int,
    val avgDuration: Int,
    val avgRested: Double?,
    /** Total minutes missing against the goal. */
    val deficit: Int,
)

/** Bad night: an hour or more short of the goal, or rested 4/10 and lower. */
fun isBadNight(day: Day, goal: Int): Boolean =
    day.total <= goal - 60 || (day.rested != null && day.rested <= 4)

/** All slumps, newest first. A day without a log breaks the run. */
fun findSlumps(days: List<Day>, goal: Int): List<Slump> {
    val result = ArrayList<Slump>()
    val run = ArrayList<Day>()
    fun flush() {
        if (run.size >= 2) {
            val rated = run.mapNotNull { it.rested }
            result.add(
                Slump(
                    from = run.first().date,
                    to = run.last().date,
                    nights = run.size,
                    avgDuration = run.map { it.total }.average().roundToInt(),
                    avgRested = if (rated.isEmpty()) null else rated.average(),
                    deficit = run.sumOf { max(0, goal - it.total) },
                ),
            )
        }
        run.clear()
    }
    for (d in days) {
        val last = run.lastOrNull()
        if (last != null && d.date.toEpochDay() - last.date.toEpochDay() != 1L) flush()
        if (isBadNight(d, goal)) run.add(d) else flush()
    }
    flush()
    result.reverse()
    return result
}

/** Average well-being for a group of similar nights. */
data class Bucket(val label: String, val nights: Int, val rested: Double?, val sleepy: Double?)

private fun bucket(label: String, days: List<Day>): Bucket {
    val r = days.mapNotNull { it.rested }
    val s = days.mapNotNull { it.sleepy }
    return Bucket(
        label = label,
        nights = days.count { it.rested != null || it.sleepy != null },
        rested = if (r.isEmpty()) null else r.average(),
        sleepy = if (s.isEmpty()) null else s.average(),
    )
}

fun byDuration(days: List<Day>): List<Bucket> {
    val edges = listOf(
        Triple("< 6ч", 0, 360),
        Triple("6–7ч", 360, 420),
        Triple("7–8ч", 420, 480),
        Triple("8–9ч", 480, 540),
        Triple("9ч +", 540, Int.MAX_VALUE),
    )
    return edges.map { (label, lo, hi) -> bucket(label, days.filter { it.total >= lo && it.total < hi }) }
}

/** Grouped by how far the bedtime was from the desired one. */
fun byBedtime(days: List<Day>, targetBed: Int): List<Bucket> {
    val groups = Array(4) { ArrayList<Day>() }
    for (d in days) {
        val late = clockDiff(d.main.bed, targetBed)
        val i = when {
            late < -SCHEDULE_TOLERANCE -> 0
            late <= SCHEDULE_TOLERANCE -> 1
            late <= 90 -> 2
            else -> 3
        }
        groups[i].add(d)
    }
    val labels = listOf("раньше цели", "в цель ±30м", "позже ≤1.5ч", "позже >1.5ч")
    return labels.mapIndexed { i, l -> bucket(l, groups[i]) }
}

/** Pearson correlation, or null when there is too little data or no variation. */
fun correlation(pairs: List<Pair<Double, Double>>): Double? {
    if (pairs.size < 7) return null
    val mx = pairs.sumOf { it.first } / pairs.size
    val my = pairs.sumOf { it.second } / pairs.size
    var sxy = 0.0
    var sxx = 0.0
    var syy = 0.0
    for ((x, y) in pairs) {
        sxy += (x - mx) * (y - my)
        sxx += (x - mx) * (x - mx)
        syy += (y - my) * (y - my)
    }
    if (sxx < 1e-9 || syy < 1e-9) return null
    return (sxy / sqrt(sxx * syy)).coerceIn(-1.0, 1.0)
}

/** The sleep length group after which you feel best (needs 3+ rated nights in it). */
fun bestDurationBucket(buckets: List<Bucket>): Bucket? {
    val usable = buckets.filter { it.nights >= 3 && it.rested != null }
    if (usable.size < 2) return null
    return usable.maxByOrNull { it.rested!! }
}

data class WeekdayStat(val index: Int, val nights: Int, val avgDuration: Int?, val avgRested: Double?)

/** Monday first. The weekday is that of the morning you woke up. */
fun weekdayStats(days: List<Day>): List<WeekdayStat> {
    val groups = days.groupBy { it.date.dayOfWeek.value - 1 }
    return (0..6).map { i ->
        val g = groups[i].orEmpty()
        val r = g.mapNotNull { it.rested }
        WeekdayStat(
            index = i,
            nights = g.size,
            avgDuration = if (g.isEmpty()) null else g.map { it.total }.average().roundToInt(),
            avgRested = if (r.isEmpty()) null else r.average(),
        )
    }
}

data class Records(
    val nights: Int,
    val entries: Int,
    val totalMinutes: Long,
    val first: LocalDate,
    val longest: Day,
    val shortest: Day,
    val bestGoalStreak: Int,
    val bestLogStreak: Int,
)

fun records(days: List<Day>, streaks: Streaks): Records? {
    if (days.isEmpty()) return null
    return Records(
        nights = days.size,
        entries = days.sumOf { it.entries.size },
        totalMinutes = days.sumOf { it.total.toLong() },
        first = days.first().date,
        longest = days.maxBy { it.total },
        shortest = days.minBy { it.total },
        bestGoalStreak = streaks.bestGoal,
        bestLogStreak = streaks.bestLog,
    )
}

enum class ReportWindow(val label: String, val days: Int?) {
    D14("14д", 14),
    D30("30д", 30),
    D90("90д", 90),
    YEAR("год", 365),
    ALL("всё", null),
}

data class Report(
    val window: ReportWindow,
    val stats: PeriodStats,
    /** The same length of time right before the window, for comparison. */
    val previous: PeriodStats?,
    val debt: Int,
    val regularity: Int?,
    val jetlag: Int?,
    val slumps: List<Slump>,
    val durationBuckets: List<Bucket>,
    val bedtimeBuckets: List<Bucket>,
    val corrDurationRested: Double?,
    val corrDurationSleepy: Double?,
    val weekdays: List<WeekdayStat>,
    val records: Records?,
)

fun buildReport(days: List<Day>, settings: Settings, today: LocalDate, window: ReportWindow): Report {
    val length = window.days
    val current = if (length == null) days else days.between(today.minusDays(length - 1L), today)
    val previous = if (length == null) null else {
        days.between(today.minusDays(2L * length - 1), today.minusDays(length.toLong()))
    }
    return Report(
        window = window,
        stats = periodStats(current, settings),
        previous = previous?.takeIf { it.isNotEmpty() }?.let { periodStats(it, settings) },
        // Debt older than two weeks is not really recoverable, so it is always a 14 day figure.
        debt = sleepDebt(days.between(today.minusDays(13), today), settings.goal),
        regularity = regularityIndex(current),
        jetlag = socialJetlag(current),
        slumps = findSlumps(current, settings.goal),
        durationBuckets = byDuration(current),
        bedtimeBuckets = byBedtime(current, settings.targetBed),
        corrDurationRested = correlation(current.mapNotNull { d -> d.rested?.let { d.total.toDouble() to it.toDouble() } }),
        corrDurationSleepy = correlation(current.mapNotNull { d -> d.sleepy?.let { d.total.toDouble() to it.toDouble() } }),
        weekdays = weekdayStats(current),
        records = records(days, streaks(days, settings.goal, today)),
    )
}

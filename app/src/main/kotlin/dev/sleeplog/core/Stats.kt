package dev.sleeplog.core

import java.time.LocalDate
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/** A night counts as "in goal" if it is at most this much shorter than desired. */
const val GOAL_TOLERANCE = 30

/** Bed / wake time counts as "on schedule" within this many minutes of the target. */
const val SCHEDULE_TOLERANCE = 30

/** Minimum nights needed before a stability score means anything. */
const val MIN_NIGHTS_FOR_STABILITY = 3

/** All sleep that ended on one calendar day. */
data class Day(val date: LocalDate, val entries: List<SleepEntry>) {
    /** The longest sleep of the day is the "night"; the rest are naps. */
    val main: SleepEntry = entries.maxWith(compareBy<SleepEntry> { it.duration }.thenByDescending { it.startAbs })
    val total: Int = entries.sumOf { it.duration }
    val naps: Int = total - main.duration
    val rested: Int? = main.rested ?: entries.firstNotNullOfOrNull { it.rested }
    val sleepy: Int? = main.sleepy ?: entries.firstNotNullOfOrNull { it.sleepy }
    val midsleep: Int = Math.floorMod(main.bed + main.duration / 2, DAY_MIN)

    fun hitsGoal(goal: Int): Boolean = total >= goal - GOAL_TOLERANCE
}

/** Groups entries (any order) into days, oldest first. */
fun groupDays(entries: List<SleepEntry>): List<Day> =
    entries.sortedWith(ENTRY_ORDER).groupBy { it.date }.map { (date, list) -> Day(date, list) }

/** Days whose date is within [from]..[to]; [days] must be sorted ascending. */
fun List<Day>.between(from: LocalDate, to: LocalDate): List<Day> {
    val start = lowerBound(from)
    val end = lowerBound(to.plusDays(1))
    return if (start >= end) emptyList() else subList(start, end)
}

private fun List<Day>.lowerBound(date: LocalDate): Int {
    var lo = 0
    var hi = size
    while (lo < hi) {
        val mid = (lo + hi) ushr 1
        if (this[mid].date < date) lo = mid + 1 else hi = mid
    }
    return lo
}

/** Mean and spread of a time of day. Both in minutes. */
data class TimeStat(val mean: Int, val sd: Int)

/** Signed shortest distance a − b on the 24h clock, in -720..719. */
fun clockDiff(a: Int, b: Int): Int = Math.floorMod(a - b + DAY_MIN / 2, DAY_MIN) - DAY_MIN / 2

/** Circular statistics, so that 23:50 and 00:10 average to 00:00 and not to noon. */
fun clockStat(minutes: List<Int>): TimeStat? {
    if (minutes.isEmpty()) return null
    var x = 0.0
    var y = 0.0
    for (m in minutes) {
        val a = m * 2 * PI / DAY_MIN
        x += cos(a)
        y += sin(a)
    }
    val mean = if (abs(x) < 1e-6 && abs(y) < 1e-6) {
        minutes.first()
    } else {
        Math.floorMod((atan2(y, x) * DAY_MIN / (2 * PI)).roundToInt(), DAY_MIN)
    }
    var sq = 0.0
    for (m in minutes) {
        val d = clockDiff(m, mean).toDouble()
        sq += d * d
    }
    return TimeStat(mean, sqrt(sq / minutes.size).roundToInt())
}

fun stdDev(values: List<Int>): Int {
    if (values.isEmpty()) return 0
    val mean = values.average()
    return sqrt(values.sumOf { (it - mean) * (it - mean) } / values.size).roundToInt()
}

data class Stability(val score: Int, val bed: Int, val wake: Int, val length: Int)

/** Spread of 15 minutes or less is perfect, 2 hours or more is zero. */
fun spreadScore(sd: Int): Int = (100 - (sd - 15) * 100.0 / 105).roundToInt().coerceIn(0, 100)

data class PeriodStats(
    val nights: Int,
    val avgDuration: Int?,
    val sdDuration: Int?,
    val bed: TimeStat?,
    val wake: TimeStat?,
    val avgRested: Double?,
    val avgSleepy: Double?,
    val goalRate: Double?,
    val bedOnTime: Double?,
    val wakeOnTime: Double?,
    val stability: Stability?,
)

fun periodStats(days: List<Day>, settings: Settings): PeriodStats {
    if (days.isEmpty()) return PeriodStats(0, null, null, null, null, null, null, null, null, null, null)
    val totals = days.map { it.total }
    val beds = days.map { it.main.bed }
    val wakes = days.map { it.main.wake }
    val bed = clockStat(beds)!!
    val wake = clockStat(wakes)!!
    val sdDur = stdDev(totals)
    val rested = days.mapNotNull { it.rested }
    val sleepy = days.mapNotNull { it.sleepy }
    val stability = if (days.size >= MIN_NIGHTS_FOR_STABILITY) {
        val b = spreadScore(bed.sd)
        val w = spreadScore(wake.sd)
        val l = spreadScore(sdDur)
        Stability((b * 0.4 + w * 0.4 + l * 0.2).roundToInt(), b, w, l)
    } else null
    val n = days.size.toDouble()
    return PeriodStats(
        nights = days.size,
        avgDuration = totals.average().roundToInt(),
        sdDuration = sdDur,
        bed = bed,
        wake = wake,
        avgRested = if (rested.isEmpty()) null else rested.average(),
        avgSleepy = if (sleepy.isEmpty()) null else sleepy.average(),
        goalRate = days.count { it.hitsGoal(settings.goal) } / n,
        bedOnTime = beds.count { abs(clockDiff(it, settings.targetBed)) <= SCHEDULE_TOLERANCE } / n,
        wakeOnTime = wakes.count { abs(clockDiff(it, settings.targetWake)) <= SCHEDULE_TOLERANCE } / n,
        stability = stability,
    )
}

/** Net shortfall against the goal over the given days; surplus nights pay it back. */
fun sleepDebt(days: List<Day>, goal: Int): Int = max(0, days.sumOf { goal - it.total })

/**
 * Sleep Regularity Index: how often you are in the same state (asleep / awake) at the same
 * clock time on two consecutive days. 100 = identical days, 0 = random.
 * Only pairs of consecutive logged days are compared. Needs at least 3 pairs.
 */
fun regularityIndex(days: List<Day>): Int? {
    var pairs = 0
    var matchSum = 0.0
    for (i in 1 until days.size) {
        val prev = days[i - 1]
        val next = days[i]
        if (next.date.toEpochDay() - prev.date.toEpochDay() != 1L) continue
        val a = intervalsInWindow(prev)
        val b = intervalsInWindow(next)
        val lenA = a.sumOf { it.second - it.first }
        val lenB = b.sumOf { it.second - it.first }
        var common = 0
        for (x in a) for (y in b) common += max(0, min(x.second, y.second) - max(x.first, y.first))
        val mismatch = (lenA + lenB - 2 * common).coerceIn(0, DAY_MIN)
        matchSum += 1.0 - mismatch.toDouble() / DAY_MIN
        pairs++
    }
    if (pairs < 3) return null
    return (-100 + 200 * (matchSum / pairs)).roundToInt()
}

/** Merged sleep intervals of a day, relative to 18:00 of the previous evening (0..1440). */
private fun intervalsInWindow(day: Day): List<Pair<Int, Int>> {
    val origin = day.date.toEpochDay() * DAY_MIN - 6 * 60
    val raw = day.entries
        .map { (it.startAbs - origin).toInt().coerceIn(0, DAY_MIN) to (it.endAbs - origin).toInt().coerceIn(0, DAY_MIN) }
        .filter { it.second > it.first }
        .sortedBy { it.first }
    val merged = ArrayList<Pair<Int, Int>>(raw.size)
    for (r in raw) {
        val last = merged.lastOrNull()
        if (last != null && r.first <= last.second) {
            merged[merged.size - 1] = last.first to max(last.second, r.second)
        } else merged.add(r)
    }
    return merged
}

data class Streaks(val currentGoal: Int, val bestGoal: Int, val currentLog: Int, val bestLog: Int)

fun streaks(days: List<Day>, goal: Int, today: LocalDate): Streaks {
    var bestGoal = 0
    var bestLog = 0
    var runGoal = 0
    var runLog = 0
    var previous: LocalDate? = null
    for (d in days) {
        val consecutive = previous != null && d.date.toEpochDay() - previous.toEpochDay() == 1L
        runLog = if (consecutive) runLog + 1 else 1
        runGoal = if (d.hitsGoal(goal)) (if (consecutive) runGoal + 1 else 1) else 0
        bestLog = max(bestLog, runLog)
        bestGoal = max(bestGoal, runGoal)
        previous = d.date
    }
    // A streak is still "alive" if its last day is today or yesterday.
    val alive = previous != null && today.toEpochDay() - previous.toEpochDay() <= 1
    return Streaks(if (alive) runGoal else 0, bestGoal, if (alive) runLog else 0, bestLog)
}

/** Difference of mid-sleep between weekends (woke on Sat/Sun) and weekdays, minutes. */
fun socialJetlag(days: List<Day>): Int? {
    val (free, work) = days.partition { it.date.dayOfWeek.value >= 6 }
    if (free.size < 2 || work.size < 2) return null
    return clockDiff(clockStat(free.map { it.midsleep })!!.mean, clockStat(work.map { it.midsleep })!!.mean)
}

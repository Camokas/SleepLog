package dev.sleeplog

import dev.sleeplog.core.Fmt
import dev.sleeplog.core.Grain
import dev.sleeplog.core.Level
import dev.sleeplog.core.PlotPeriod
import dev.sleeplog.core.ReportWindow
import dev.sleeplog.core.Settings
import dev.sleeplog.core.buildHome
import dev.sleeplog.core.buildReport
import dev.sleeplog.core.buildSeries
import dev.sleeplog.core.byBedtime
import dev.sleeplog.core.clockDiff
import dev.sleeplog.core.clockStat
import dev.sleeplog.core.correlation
import dev.sleeplog.core.findSlumps
import dev.sleeplog.core.groupDays
import dev.sleeplog.core.maxPage
import dev.sleeplog.core.mergeEntries
import dev.sleeplog.core.periodStats
import dev.sleeplog.core.regularityIndex
import dev.sleeplog.core.sleepDebt
import dev.sleeplog.core.socialJetlag
import dev.sleeplog.core.streaks
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import kotlin.math.abs

class CoreTest {
    private val settings = Settings() // 23:00 → 07:00

    private fun nights(count: Int, bed: Int = hm(23), wake: Int = hm(7), rested: Int? = 8) =
        (count - 1 downTo 0).map { entry(TODAY.minusDays(it.toLong()), bed, wake, rested) }

    @Test
    fun durationCrossesMidnight() {
        assertEquals(hm(8), entry(bed = hm(23), wake = hm(7)).duration)
        assertEquals(hm(8), entry(bed = hm(2), wake = hm(10)).duration)
        assertEquals(hm(23, 59), entry(bed = hm(7, 1), wake = hm(7)).duration)
        assertFalse(entry(bed = hm(7), wake = hm(7)).isValid())
        assertFalse(entry(rested = 11).isValid())
    }

    @Test
    fun overlapUsesAbsoluteTime() {
        val night = entry(TODAY, hm(23), hm(7))
        assertTrue(night.overlaps(entry(TODAY.minusDays(1), hm(22), hm(23, 30))
            .copy(date = TODAY, bed = hm(6), wake = hm(8))))
        assertFalse(night.overlaps(entry(TODAY, hm(15), hm(16))))
        // The previous night does not collide with this one.
        assertFalse(night.overlaps(entry(TODAY.minusDays(1), hm(23), hm(7))))
        // Touching intervals are fine.
        assertFalse(night.overlaps(entry(TODAY, hm(7), hm(8))))
    }

    @Test
    fun clockAverageWrapsAroundMidnight() {
        val stat = clockStat(listOf(hm(23, 50), hm(0, 10)))!!
        assertEquals(0, stat.mean)
        assertEquals(10, stat.sd)
        assertEquals(-20, clockDiff(hm(23, 50), hm(0, 10)))
        assertEquals(20, clockDiff(hm(0, 10), hm(23, 50)))
    }

    @Test
    fun perfectRoutineScoresFull() {
        val stats = periodStats(groupDays(nights(10)), settings)
        assertEquals(100, stats.stability!!.score)
        assertEquals(1.0, stats.goalRate!!, 1e-9)
        assertEquals(1.0, stats.bedOnTime!!, 1e-9)
        assertEquals(hm(8), stats.avgDuration)
        assertEquals(100, regularityIndex(groupDays(nights(10))))
    }

    @Test
    fun chaoticRoutineScoresLow() {
        val entries = (0 until 10).map {
            val bed = if (it % 2 == 0) hm(21) else hm(3)
            val wake = if (it % 2 == 0) hm(3) else hm(13)
            entry(TODAY.minusDays(it.toLong()), bed, wake)
        }
        val days = groupDays(entries)
        assertTrue(periodStats(days, settings).stability!!.score < 20)
        assertTrue(regularityIndex(days)!! < 50)
    }

    @Test
    fun stabilityNeedsThreeNights() {
        assertNull(periodStats(groupDays(nights(2)), settings).stability)
        assertNotNull(periodStats(groupDays(nights(3)), settings).stability)
    }

    @Test
    fun napsAddToTheDayButDoNotMoveBedtime() {
        val days = groupDays(listOf(entry(TODAY, hm(23), hm(6), rested = 4), entry(TODAY, hm(15), hm(16))))
        val day = days.single()
        assertEquals(hm(8), day.total)
        assertEquals(hm(1), day.naps)
        assertEquals(hm(23), day.main.bed)
        assertEquals(4, day.rested)
    }

    @Test
    fun debtIsPaidBackBySurplus() {
        val days = groupDays(listOf(
            entry(TODAY.minusDays(1), hm(1), hm(7)), // −2h
            entry(TODAY, hm(22), hm(7)), // +1h
        ))
        assertEquals(60, sleepDebt(days, settings.goal))
        assertEquals(0, sleepDebt(groupDays(nights(3, hm(21), hm(8))), settings.goal))
    }

    @Test
    fun streaksBreakOnGapsAndShortNights() {
        val entries = nights(5) + entry(TODAY.minusDays(7), hm(23), hm(7))
        val s = streaks(groupDays(entries), settings.goal, TODAY)
        assertEquals(5, s.currentGoal)
        assertEquals(5, s.bestLog)
        // Not logged since two days ago: the streak is over, the record stays.
        val old = streaks(groupDays(nights(4)), settings.goal, TODAY.plusDays(2))
        assertEquals(0, old.currentGoal)
        assertEquals(4, old.bestGoal)
        val broken = streaks(groupDays(nights(4) + entry(TODAY.plusDays(1), hm(4), hm(7))), settings.goal, TODAY.plusDays(1))
        assertEquals(0, broken.currentGoal)
        assertEquals(5, broken.currentLog)
    }

    @Test
    fun slumpsNeedTwoBadNightsInARow() {
        fun night(back: Int, bad: Boolean) =
            entry(TODAY.minusDays(back.toLong()), if (bad) hm(2) else hm(23), hm(7), rested = if (bad) 3 else 8)
        // good, bad, good, bad bad bad, good, bad, (gap), bad
        val entries = listOf(
            night(10, false), night(9, true), night(8, false),
            night(7, true), night(6, true), night(5, true),
            night(4, false), night(3, true), night(1, true),
        )
        val slumps = findSlumps(groupDays(entries), settings.goal)
        assertEquals(1, slumps.size)
        assertEquals(3, slumps[0].nights)
        assertEquals(TODAY.minusDays(7), slumps[0].from)
        assertEquals(TODAY.minusDays(5), slumps[0].to)
        assertEquals(3 * hm(3), slumps[0].deficit)
    }

    @Test
    fun feelingBadCountsAsBadEvenWithEnoughSleep() {
        val days = groupDays(nights(3, rested = 2))
        assertEquals(3, findSlumps(days, settings.goal).single().nights)
    }

    @Test
    fun socialJetlagComparesWeekends() {
        val entries = (0 until 14).map {
            val date = TODAY.minusDays(it.toLong())
            if (date.dayOfWeek.value >= 6) entry(date, hm(1), hm(10)) else entry(date, hm(23), hm(7))
        }
        // weekend mid-sleep 05:30, weekday 03:00
        assertEquals(150, socialJetlag(groupDays(entries)))
    }

    @Test
    fun correlationDetectsDirection() {
        val up = (1..10).map { it.toDouble() to it * 2.0 }
        assertEquals(1.0, correlation(up)!!, 1e-9)
        assertNull(correlation(up.take(5)))
        assertNull(correlation((1..10).map { it.toDouble() to 5.0 }))
    }

    @Test
    fun bedtimeGroupsAreRelativeToTarget() {
        val days = groupDays(listOf(
            entry(TODAY.minusDays(3), hm(21), hm(7), rested = 9),
            entry(TODAY.minusDays(2), hm(23, 20), hm(7), rested = 7),
            entry(TODAY.minusDays(1), hm(0), hm(7), rested = 5),
            entry(TODAY, hm(2), hm(7), rested = 3),
        ))
        assertEquals(listOf(1, 1, 1, 1), byBedtime(days, hm(23)).map { it.nights })
    }

    @Test
    fun homeAsksForSleepinessOnlyWhenItCanBeKnown() {
        val days = groupDays(listOf(entry(TODAY, hm(23), hm(7))))
        assertNull(buildHome(days, settings, TODAY, hourNow = 8, lastExportAt = null).askSleepy)
        assertNotNull(buildHome(days, settings, TODAY, hourNow = 18, lastExportAt = null).askSleepy)
        assertNotNull(buildHome(days, settings, TODAY.plusDays(1), hourNow = 8, lastExportAt = null).askSleepy)
        assertNull(buildHome(days, settings, TODAY.plusDays(3), hourNow = 18, lastExportAt = null).askSleepy)
    }

    @Test
    fun homeListsMissingDaysAfterTheFirstRecord() {
        val days = groupDays(listOf(
            entry(TODAY.minusDays(4), hm(23), hm(7)),
            entry(TODAY.minusDays(2), hm(23), hm(7)),
        ))
        val missing = buildHome(days, settings, TODAY, 10, null).missing
        assertEquals(listOf(TODAY, TODAY.minusDays(1), TODAY.minusDays(3)), missing)
    }

    @Test
    fun homeWarnsAboutRepeatedShortNights() {
        val home = buildHome(groupDays(nights(4, hm(3), hm(7))), settings, TODAY, 10, null)
        assertEquals(Level.ERR, home.insights.first().level)
        assertTrue(home.insights.size <= 5)
    }

    @Test
    fun emptyLogIsHandledEverywhere() {
        val home = buildHome(emptyList(), settings, TODAY, 10, null)
        assertNull(home.last)
        assertTrue(home.insights.isEmpty())
        assertTrue(home.missing.isEmpty())
        for (window in ReportWindow.entries) {
            val report = buildReport(emptyList(), settings, TODAY, window)
            assertEquals(0, report.stats.nights)
            assertNull(report.records)
        }
        for (period in PlotPeriod.entries) {
            assertTrue(buildSeries(emptyList(), period, TODAY, 0).isEmpty)
            assertEquals(0, maxPage(emptyList(), period, TODAY))
        }
    }

    @Test
    fun seriesCoversEveryDayExactlyOnce() {
        val days = groupDays(sampleHistory(1200))
        for (period in PlotPeriod.entries) {
            var seen = 0
            val pages = maxPage(days, period, TODAY)
            for (page in 0..pages) {
                val series = buildSeries(days, period, TODAY, page)
                assertEquals(series.from, series.points.first().from)
                assertEquals(series.to, series.points.last().to)
                for (i in 1 until series.points.size) {
                    assertEquals(series.points[i - 1].to.plusDays(1), series.points[i].from)
                }
                assertTrue("too many columns", series.points.size <= 130)
                seen += series.points.sumOf { it.nights }
            }
            assertEquals(period.name, days.size, seen)
        }
        assertEquals(Grain.DAY, buildSeries(days, PlotPeriod.QUARTER, TODAY, 0).grain)
        assertEquals(Grain.WEEK, buildSeries(days, PlotPeriod.YEAR, TODAY, 0).grain)
        assertEquals(Grain.MONTH, buildSeries(days, PlotPeriod.ALL, TODAY, 0).grain)
    }

    @Test
    fun tenYearsOfDataStayFast() {
        val entries = sampleHistory(3650)
        // Warm up the JIT, then time one full recompute of everything the app derives.
        repeat(3) { recompute(entries) }
        val start = System.nanoTime()
        recompute(entries)
        val millis = (System.nanoTime() - start) / 1_000_000
        println("full recompute of ${entries.size} entries: ${millis}ms")
        assertTrue("took ${millis}ms", millis < 500)
    }

    private fun recompute(entries: List<dev.sleeplog.core.SleepEntry>) {
        val days = groupDays(entries)
        buildLog(days)
        buildHome(days, settings, TODAY, 18, null)
        ReportWindow.entries.forEach { buildReport(days, settings, TODAY, it) }
        PlotPeriod.entries.forEach { buildSeries(days, it, TODAY, 0) }
    }

    @Test
    fun mergeKeepsTheNewerVersionAndNeverDuplicates() {
        val a = entry(TODAY, hm(23), hm(7), rested = 5, id = "a", updatedAt = 10)
        val b = entry(TODAY.minusDays(1), hm(23), hm(7), id = "b", updatedAt = 10)
        val newerA = a.copy(rested = 9, updatedAt = 20)
        val olderB = b.copy(note = "old", updatedAt = 5)
        val c = entry(TODAY.minusDays(2), id = "c")
        // The same night recorded under another id.
        val twinOfB = b.copy(id = "zzz", updatedAt = 1)

        val result = mergeEntries(listOf(a, b), listOf(newerA, olderB, c, twinOfB))
        assertEquals(1, result.added)
        assertEquals(1, result.updated)
        assertEquals(2, result.unchanged)
        assertEquals(listOf("c", "b", "a"), result.entries.map { it.id })
        assertEquals(9, result.entries.last().rested)
        assertEquals("", result.entries[1].note)

        // Merging the same file again changes nothing.
        val again = mergeEntries(result.entries, listOf(newerA, olderB, c, twinOfB))
        assertEquals(0, again.added + again.updated)
        assertEquals(result.entries, again.entries)
    }

    @Test
    fun mergeNewerTwinReplacesInsteadOfAdding() {
        val old = entry(TODAY, id = "old", updatedAt = 1)
        val newer = old.copy(id = "new", rested = 7, updatedAt = 2)
        val result = mergeEntries(listOf(old), listOf(newer))
        assertEquals(listOf(newer), result.entries)
        assertEquals(1, result.updated)
    }

    @Test
    fun formatting() {
        assertEquals("07:05", Fmt.time(hm(7, 5)))
        assertEquals("7ч 05м", Fmt.duration(hm(7, 5)))
        assertEquals("−1ч 00м", Fmt.delta(-60))
        assertEquals("+35м", Fmt.delta(35))
        assertEquals("7.5ч", Fmt.hours(hm(7, 30)))
        assertEquals("1 ночь", Fmt.nights(1))
        assertEquals("3 ночи", Fmt.nights(3))
        assertEquals("11 ночей", Fmt.nights(11))
        assertEquals("21 ночь", Fmt.nights(21))
        assertEquals("вс, 29 ноября", Fmt.longDate(LocalDate.of(2026, 11, 29)))
        assertEquals("7.0", Fmt.number(6.96))
        assertTrue(abs(0) == 0)
    }
}

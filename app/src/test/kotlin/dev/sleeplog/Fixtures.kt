package dev.sleeplog

import dev.sleeplog.core.DAY_MIN
import dev.sleeplog.core.SleepEntry
import java.time.LocalDate
import kotlin.random.Random

/** The "today" used by all tests: a Sunday. */
val TODAY: LocalDate = LocalDate.of(2026, 11, 29)

fun hm(hours: Int, minutes: Int = 0): Int = hours * 60 + minutes

fun entry(
    date: LocalDate = TODAY,
    bed: Int = hm(23),
    wake: Int = hm(7),
    rested: Int? = null,
    sleepy: Int? = null,
    note: String = "",
    id: String = "$date-$bed-$wake",
    updatedAt: Long = 1,
) = SleepEntry(id, date, bed, wake, rested, sleepy, note, createdAt = 1, updatedAt = updatedAt)

/**
 * Believable history ending on [end]: later nights on weekends, a couple of bad stretches,
 * ratings that follow sleep length, some naps and some forgotten days.
 */
fun sampleHistory(days: Int, end: LocalDate = TODAY, seed: Int = 7): List<SleepEntry> {
    val random = Random(seed)
    val result = ArrayList<SleepEntry>(days + days / 10)
    for (back in days - 1 downTo 0) {
        val date = end.minusDays(back.toLong())
        if (back in 3..days && random.nextInt(100) < 4) continue
        val weekend = date.dayOfWeek.value >= 6
        val slump = back % 53 in 17..21
        var bed = hm(23, 10) + (if (weekend) 75 else 0) + (if (slump) 150 else 0) + random.nextInt(-35, 45)
        var length = hm(7, 45) + (if (weekend) 30 else 0) - (if (slump) 170 else 0) + random.nextInt(-50, 55)
        bed = bed / 5 * 5
        length = length / 5 * 5
        val rested = ((length - 240) / 32 + random.nextInt(-1, 2)).coerceIn(0, 10)
        result.add(
            entry(
                date = date,
                bed = Math.floorMod(bed, DAY_MIN),
                wake = Math.floorMod(bed + length, DAY_MIN),
                rested = rested,
                sleepy = if (back == 0) null else (10 - rested + random.nextInt(-2, 2)).coerceIn(0, 10),
                note = when {
                    slump && back % 53 == 19 -> "дедлайн, сидели до ночи"
                    back % 31 == 2 -> "кофе после обеда"
                    else -> ""
                },
            ),
        )
        if (back % 23 == 5) result.add(entry(date, hm(15, 0), hm(15, 40)))
    }
    return result
}

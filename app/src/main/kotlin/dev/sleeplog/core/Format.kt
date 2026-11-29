package dev.sleeplog.core

import java.time.LocalDate
import kotlin.math.abs
import kotlin.math.roundToInt

/** All user-facing number / date formatting lives here so it stays consistent. */
object Fmt {
    private val WEEKDAYS = arrayOf("пн", "вт", "ср", "чт", "пт", "сб", "вс")
    private val MONTHS = arrayOf(
        "январь", "февраль", "март", "апрель", "май", "июнь",
        "июль", "август", "сентябрь", "октябрь", "ноябрь", "декабрь",
    )
    private val MONTHS_GEN = arrayOf(
        "января", "февраля", "марта", "апреля", "мая", "июня",
        "июля", "августа", "сентября", "октября", "ноября", "декабря",
    )
    private val MONTHS_SHORT = arrayOf(
        "янв", "фев", "мар", "апр", "май", "июн", "июл", "авг", "сен", "окт", "ноя", "дек",
    )

    private fun two(v: Int): String = if (v < 10) "0$v" else v.toString()

    /** 23:05 */
    fun time(minute: Int): String {
        val m = Math.floorMod(minute, DAY_MIN)
        return "${two(m / 60)}:${two(m % 60)}"
    }

    /** 7ч 05м */
    fun duration(minutes: Int): String {
        val v = abs(minutes)
        val sign = if (minutes < 0) "−" else ""
        return when {
            v < 60 -> "$sign${v}м"
            else -> "$sign${v / 60}ч ${two(v % 60)}м"
        }
    }

    /** +35м / −1ч 05м / ±0м */
    fun delta(minutes: Int): String = when {
        minutes > 0 -> "+${duration(minutes)}"
        minutes < 0 -> duration(minutes)
        else -> "±0м"
    }

    /** 7.5ч — for chart axes. */
    fun hours(minutes: Int): String {
        val tenths = (minutes / 6.0).roundToInt()
        return if (tenths % 10 == 0) "${tenths / 10}ч" else "${tenths / 10}.${tenths % 10}ч"
    }

    fun number(v: Double): String {
        val tenths = (v * 10).roundToInt()
        return "${if (tenths < 0) "-" else ""}${abs(tenths) / 10}.${abs(tenths) % 10}"
    }

    fun signed(v: Double): String = when {
        (v * 10).roundToInt() > 0 -> "+${number(v)}"
        (v * 10).roundToInt() < 0 -> "−${number(-v)}"
        else -> "±0.0"
    }

    fun percent(share: Double): String = "${(share * 100).roundToInt()}%"

    fun weekday(date: LocalDate): String = WEEKDAYS[date.dayOfWeek.value - 1]

    fun weekdayByIndex(i: Int): String = WEEKDAYS[i]

    /** 29.11 */
    fun dayMonth(date: LocalDate): String = "${two(date.dayOfMonth)}.${two(date.monthValue)}"

    /** 29.11.2026 */
    fun fullDate(date: LocalDate): String = "${dayMonth(date)}.${date.year}"

    /** 29.11, or 29.11.25 when the year differs from [today]'s. */
    fun smartDate(date: LocalDate, today: LocalDate): String =
        if (date.year == today.year) dayMonth(date) else "${dayMonth(date)}.${two(date.year % 100)}"

    /** вс, 29 ноября */
    fun longDate(date: LocalDate): String =
        "${weekday(date)}, ${date.dayOfMonth} ${MONTHS_GEN[date.monthValue - 1]}"

    /** ноябрь 2026 */
    fun month(date: LocalDate): String = "${MONTHS[date.monthValue - 1]} ${date.year}"

    fun monthShort(date: LocalDate): String = MONTHS_SHORT[date.monthValue - 1]

    fun relativeDay(date: LocalDate, today: LocalDate): String? = when (date.toEpochDay() - today.toEpochDay()) {
        0L -> "сегодня"
        -1L -> "вчера"
        -2L -> "позавчера"
        else -> null
    }

    /** Russian plural: plural(n, "ночь", "ночи", "ночей"). */
    fun plural(n: Int, one: String, few: String, many: String): String {
        val a = abs(n) % 100
        val b = a % 10
        return when {
            a in 11..14 -> many
            b == 1 -> one
            b in 2..4 -> few
            else -> many
        }
    }

    fun nights(n: Int): String = "$n ${plural(n, "ночь", "ночи", "ночей")}"
    fun days(n: Int): String = "$n ${plural(n, "день", "дня", "дней")}"
    fun records(n: Int): String = "$n ${plural(n, "запись", "записи", "записей")}"
}

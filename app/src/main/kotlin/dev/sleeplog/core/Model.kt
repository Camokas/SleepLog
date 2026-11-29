package dev.sleeplog.core

import java.time.LocalDate

const val DAY_MIN = 1440
const val NOTE_LIMIT = 500

/** Minutes between two wall-clock times, going forward from [bed] to [wake] (0..1439). */
fun durationBetween(bed: Int, wake: Int): Int = Math.floorMod(wake - bed, DAY_MIN)

/**
 * One sleep interval.
 *
 * [date] is the day you woke up. [bed] and [wake] are wall-clock minutes from midnight;
 * if [bed] is later in the day than [wake], the sleep started the previous evening.
 */
data class SleepEntry(
    val id: String,
    val date: LocalDate,
    val bed: Int,
    val wake: Int,
    /** How rested you felt, 0..10. */
    val rested: Int? = null,
    /** How sleepy you were during the day, 0..10. */
    val sleepy: Int? = null,
    val note: String = "",
    val createdAt: Long = 0L,
    val updatedAt: Long = 0L,
) {
    val duration: Int get() = durationBetween(bed, wake)

    /** Absolute minute (since 1970-01-01 00:00 local) of waking up. */
    val endAbs: Long get() = date.toEpochDay() * DAY_MIN + wake

    /** Absolute minute of falling asleep. */
    val startAbs: Long get() = endAbs - duration

    fun isValid(): Boolean =
        id.isNotBlank() &&
            date.year in 1970..2200 &&
            bed in 0 until DAY_MIN &&
            wake in 0 until DAY_MIN &&
            duration > 0 &&
            (rested == null || rested in 0..10) &&
            (sleepy == null || sleepy in 0..10)

    fun overlaps(other: SleepEntry): Boolean = startAbs < other.endAbs && other.startAbs < endAbs
}

/** Chronological order used everywhere in the app. */
val ENTRY_ORDER: Comparator<SleepEntry> =
    compareBy<SleepEntry> { it.date }.thenBy { it.startAbs }.thenBy { it.id }

enum class Accent(val key: String) {
    GREEN("green"),
    AMBER("amber"),
    CYAN("cyan"),
    VIOLET("violet");

    companion object {
        fun fromKey(key: String?): Accent = entries.firstOrNull { it.key == key } ?: GREEN
    }
}

data class Settings(
    val targetBed: Int = 23 * 60,
    val targetWake: Int = 7 * 60,
    val accent: Accent = Accent.GREEN,
    val haptics: Boolean = true,
    val animations: Boolean = true,
    /** Step of the minute wheel in the editor: 1 or 5. */
    val minuteStep: Int = 5,
) {
    /** Desired sleep length in minutes. */
    val goal: Int get() = durationBetween(targetBed, targetWake).let { if (it == 0) 8 * 60 else it }

    /** Middle of the desired sleep window (wall-clock minute). */
    val targetMid: Int get() = Math.floorMod(targetBed + goal / 2, DAY_MIN)

    fun sanitized(): Settings = copy(
        targetBed = Math.floorMod(targetBed, DAY_MIN),
        targetWake = Math.floorMod(targetWake, DAY_MIN),
        minuteStep = if (minuteStep == 1) 1 else 5,
    )
}

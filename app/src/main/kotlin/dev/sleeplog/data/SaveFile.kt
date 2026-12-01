package dev.sleeplog.data

import dev.sleeplog.core.Accent
import dev.sleeplog.core.ENTRY_ORDER
import dev.sleeplog.core.Fmt
import dev.sleeplog.core.NOTE_LIMIT
import dev.sleeplog.core.Settings
import dev.sleeplog.core.SleepEntry
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.temporal.ChronoUnit
import java.util.UUID

class SaveFileException(message: String) : Exception(message)

data class ParsedSave(
    val entries: List<SleepEntry>,
    val settings: Settings?,
    /** Records in the file that were broken and left out. */
    val skipped: Int,
    val exportedAt: String?,
    /** Remembered deletions (id → time); absent in files from version 1.0. */
    val deleted: Map<String, Long> = emptyMap(),
    /** When the sleep goal was last changed; 0 if unknown. */
    val goalUpdatedAt: Long = 0,
)

/**
 * The save file: plain UTF-8 JSON, one record per line, readable and editable by hand.
 * The same format is used for exports, for the automatic local backups and for the file
 * kept in Dropbox. Version 1.0 of the app reads it too and ignores the newer fields.
 */
object SaveFile {
    const val FORMAT = "sleeplog"
    const val VERSION = 1

    fun encode(
        entries: List<SleepEntry>,
        settings: Settings,
        now: LocalDateTime = LocalDateTime.now(),
        deleted: Map<String, Long> = emptyMap(),
        goalUpdatedAt: Long = 0,
    ): String {
        val sb = StringBuilder(256 + entries.size * 190 + deleted.size * 60)
        sb.append("{\n")
        sb.append("\"format\": \"").append(FORMAT).append("\",\n")
        sb.append("\"version\": ").append(VERSION).append(",\n")
        sb.append("\"exportedAt\": \"").append(now.truncatedTo(ChronoUnit.SECONDS)).append("\",\n")
        sb.append("\"settings\": ").append(encodeSettings(settings)).append(",\n")
        sb.append("\"goalUpdated\": ").append(goalUpdatedAt).append(",\n")
        if (deleted.isNotEmpty()) {
            sb.append("\"deleted\": [")
            deleted.toSortedMap().entries.forEachIndexed { i, (id, at) ->
                sb.append(if (i == 0) "\n" else ",\n")
                sb.append(JSONObject().put("id", id).put("at", at).toString())
            }
            sb.append("\n],\n")
        }
        sb.append("\"count\": ").append(entries.size).append(",\n")
        sb.append("\"entries\": [")
        entries.forEachIndexed { i, e ->
            sb.append(if (i == 0) "\n" else ",\n")
            sb.append(encodeEntry(e))
        }
        sb.append("\n]\n}\n")
        return sb.toString()
    }

    private fun encodeSettings(s: Settings): String = JSONObject()
        .put("targetBed", Fmt.time(s.targetBed))
        .put("targetWake", Fmt.time(s.targetWake))
        .put("accent", s.accent.key)
        .put("haptics", s.haptics)
        .put("animations", s.animations)
        .put("minuteStep", s.minuteStep)
        .toString()

    private fun encodeEntry(e: SleepEntry): String = JSONObject()
        .put("id", e.id)
        .put("date", e.date.toString())
        .put("bed", Fmt.time(e.bed))
        .put("wake", Fmt.time(e.wake))
        .put("rested", e.rested ?: JSONObject.NULL)
        .put("sleepy", e.sleepy ?: JSONObject.NULL)
        .put("note", e.note)
        .put("created", e.createdAt)
        .put("updated", e.updatedAt)
        .toString()

    fun decode(text: String): ParsedSave {
        val root = try {
            JSONObject(text.removePrefix("\uFEFF"))
        } catch (e: JSONException) {
            throw SaveFileException("файл повреждён или это не JSON")
        }
        if (root.optString("format") != FORMAT) {
            throw SaveFileException("это не файл сохранения SleepLog")
        }
        if (root.has("cipher")) {
            throw SaveFileException("это зашифрованный файл синхронизации — он открывается через Dropbox sync с паролем")
        }
        val version = root.optInt("version", 0)
        if (version < 1) throw SaveFileException("в файле не указана версия")
        if (version > VERSION) {
            throw SaveFileException("файл создан более новой версией приложения (v$version)")
        }
        val array: JSONArray = root.optJSONArray("entries")
            ?: throw SaveFileException("в файле нет списка записей")
        // "count" is informational only: a cut-off file does not parse at all, and
        // removing a line by hand must not make the file unreadable.

        val byId = LinkedHashMap<String, SleepEntry>(array.length())
        var skipped = 0
        for (i in 0 until array.length()) {
            val entry = array.optJSONObject(i)?.let(::decodeEntry)
            if (entry == null) {
                skipped++
                continue
            }
            val old = byId[entry.id]
            if (old == null || entry.updatedAt >= old.updatedAt) byId[entry.id] = entry
        }
        if (array.length() > 0 && byId.isEmpty()) {
            throw SaveFileException("ни одну запись не удалось прочитать")
        }
        return ParsedSave(
            entries = byId.values.sortedWith(ENTRY_ORDER),
            settings = root.optJSONObject("settings")?.let(::decodeSettings),
            skipped = skipped,
            exportedAt = root.optString("exportedAt").ifBlank { null },
            deleted = decodeDeleted(root.optJSONArray("deleted")),
            goalUpdatedAt = root.optLong("goalUpdated", 0L),
        )
    }

    private fun decodeDeleted(array: JSONArray?): Map<String, Long> {
        if (array == null) return emptyMap()
        val result = HashMap<String, Long>(array.length())
        for (i in 0 until array.length()) {
            val item = array.optJSONObject(i) ?: continue
            val id = item.optString("id")
            if (id.isNotBlank()) result[id] = maxOf(item.optLong("at"), result[id] ?: 0L)
        }
        return result
    }

    private fun decodeEntry(o: JSONObject): SleepEntry? = try {
        val date = LocalDate.parse(o.getString("date"))
        val bed = parseTime(o.getString("bed"))
        val wake = parseTime(o.getString("wake"))
        if (bed == null || wake == null) {
            null
        } else {
            // A hand-written record may have no id; derive a stable one so re-imports don't duplicate it.
            val id = o.optString("id").ifBlank {
                UUID.nameUUIDFromBytes("$date/$bed/$wake".toByteArray()).toString()
            }
            val entry = SleepEntry(
                id = id,
                date = date,
                bed = bed,
                wake = wake,
                rested = rating(o, "rested"),
                sleepy = rating(o, "sleepy"),
                note = (if (o.isNull("note")) "" else o.optString("note")).take(NOTE_LIMIT),
                createdAt = o.optLong("created", 0L),
                updatedAt = o.optLong("updated", 0L),
            )
            entry.takeIf { it.isValid() }
        }
    } catch (e: Exception) {
        null
    }

    /** Missing or null stays null; anything unreadable makes the whole record invalid. */
    private fun rating(o: JSONObject, key: String): Int? = if (o.isNull(key)) null else o.getInt(key)

    private fun decodeSettings(o: JSONObject): Settings {
        val d = Settings()
        return Settings(
            targetBed = parseTime(o.optString("targetBed")) ?: d.targetBed,
            targetWake = parseTime(o.optString("targetWake")) ?: d.targetWake,
            accent = Accent.fromKey(o.optString("accent")),
            haptics = o.optBoolean("haptics", d.haptics),
            animations = o.optBoolean("animations", d.animations),
            minuteStep = o.optInt("minuteStep", d.minuteStep),
        ).sanitized()
    }

    fun parseTime(text: String): Int? {
        val parts = text.trim().split(':')
        if (parts.size != 2) return null
        val h = parts[0].toIntOrNull() ?: return null
        val m = parts[1].toIntOrNull() ?: return null
        return if (h in 0..23 && m in 0..59) h * 60 + m else null
    }

    /** Spreadsheet-friendly export. Not meant for importing back. */
    fun encodeCsv(entries: List<SleepEntry>): String {
        val sb = StringBuilder("\uFEFFdate,bed,wake,duration_min,rested,sleepy,note\r\n")
        for (e in entries) {
            sb.append(e.date).append(',')
                .append(Fmt.time(e.bed)).append(',')
                .append(Fmt.time(e.wake)).append(',')
                .append(e.duration).append(',')
                .append(e.rested ?: "").append(',')
                .append(e.sleepy ?: "").append(',')
                .append(csvField(e.note)).append("\r\n")
        }
        return sb.toString()
    }

    private fun csvField(text: String): String {
        // Leading =+-@ would be executed as a formula by spreadsheet programs.
        val safe = if (text.isNotEmpty() && text[0] in "=+-@") "'$text" else text
        return if (safe.any { it == ',' || it == '"' || it == '\n' || it == '\r' }) {
            "\"" + safe.replace("\"", "\"\"") + "\""
        } else safe
    }
}

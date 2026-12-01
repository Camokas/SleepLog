package dev.sleeplog.data

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import android.database.sqlite.SQLiteOpenHelper
import dev.sleeplog.core.SleepEntry
import java.io.File
import java.time.LocalDate

/**
 * Moves a damaged database out of the way instead of deleting it
 * (Android's default handler would simply erase the user's data).
 */
class QuarantineHandler(private val file: File) : DatabaseErrorHandler {
    /** Where the damaged file went, once corruption has been detected. */
    @Volatile
    var quarantined: File? = null
        private set

    override fun onCorruption(db: SQLiteDatabase) {
        // When damage is found while opening, Android retries on this very object right
        // after we return, so it must only be closed if it was actually open.
        if (db.isOpen) runCatching { db.close() }
        quarantine()
    }

    fun quarantine() {
        if (!file.exists()) return
        val target = File(file.path + ".corrupt-" + System.currentTimeMillis())
        if (!file.renameTo(target)) {
            // Never delete the original unless a copy is safely on disk.
            file.copyTo(target, overwrite = true)
            file.delete()
        }
        File(file.path + "-journal").let { j ->
            if (j.exists()) j.renameTo(File(target.path + "-journal"))
        }
        File(file.path + "-wal").delete()
        File(file.path + "-shm").delete()
        quarantined = target
    }
}

class SleepDatabase(
    context: Context,
    name: String,
    val errorHandler: QuarantineHandler = QuarantineHandler(context.getDatabasePath(name)),
) : SQLiteOpenHelper(context, name, null, SCHEMA_VERSION, errorHandler) {

    override fun onConfigure(db: SQLiteDatabase) {
        // Rollback journal + FULL sync: a committed save survives a power cut.
        db.disableWriteAheadLogging()
        db.rawQuery("PRAGMA synchronous=FULL", null).use { it.moveToFirst() }
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE entries(
                id TEXT PRIMARY KEY NOT NULL,
                date INTEGER NOT NULL,
                bed INTEGER NOT NULL,
                wake INTEGER NOT NULL,
                rested INTEGER,
                sleepy INTEGER,
                note TEXT NOT NULL DEFAULT '',
                created INTEGER NOT NULL DEFAULT 0,
                updated INTEGER NOT NULL DEFAULT 0
            )
            """.trimIndent(),
        )
        db.execSQL("CREATE INDEX entries_date ON entries(date)")
        db.execSQL("CREATE TABLE meta(key TEXT PRIMARY KEY NOT NULL, value TEXT NOT NULL)")
        createTombstones(db)
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        // Additive steps only, run by Android inside one transaction. Never drop user data.
        if (oldVersion < 2) createTombstones(db)
    }

    /** Version 2: remembered deletions, needed to synchronise between devices. */
    private fun createTombstones(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE IF NOT EXISTS tombstones(id TEXT PRIMARY KEY NOT NULL, deleted INTEGER NOT NULL)")
    }

    /** True when SQLite's own consistency check passes. */
    fun isHealthy(): Boolean =
        readableDatabase.rawQuery("PRAGMA quick_check", null).use {
            it.moveToFirst() && it.getString(0).equals("ok", ignoreCase = true)
        }

    fun loadEntries(): List<SleepEntry> =
        readableDatabase.rawQuery("SELECT $COLUMNS FROM entries ORDER BY date, id", null).use { c ->
            val list = ArrayList<SleepEntry>(c.count)
            while (c.moveToNext()) readEntry(c)?.let(list::add)
            list
        }

    fun loadTombstones(): Map<String, Long> =
        readableDatabase.rawQuery("SELECT id, deleted FROM tombstones", null).use { c ->
            val map = HashMap<String, Long>(c.count)
            while (c.moveToNext()) map[c.getString(0)] = c.getLong(1)
            map
        }

    fun loadMeta(): Map<String, String> =
        readableDatabase.rawQuery("SELECT key, value FROM meta", null).use { c ->
            val map = HashMap<String, String>()
            while (c.moveToNext()) map[c.getString(0)] = c.getString(1)
            map
        }

    /** Runs [block] atomically: either every change in it is saved or none. */
    fun <T> transaction(block: Writer.() -> T): T {
        val db = writableDatabase
        db.beginTransaction()
        try {
            val result = Writer(db).block()
            db.setTransactionSuccessful()
            return result
        } finally {
            db.endTransaction()
        }
    }

    class Writer(private val db: SQLiteDatabase) {
        fun put(e: SleepEntry) {
            val values = ContentValues().apply {
                put("id", e.id)
                put("date", e.date.toEpochDay())
                put("bed", e.bed)
                put("wake", e.wake)
                put("rested", e.rested)
                put("sleepy", e.sleepy)
                put("note", e.note)
                put("created", e.createdAt)
                put("updated", e.updatedAt)
            }
            db.insertWithOnConflict("entries", null, values, SQLiteDatabase.CONFLICT_REPLACE)
                .also { if (it == -1L) throw SQLiteException("insert failed") }
        }

        fun delete(id: String) {
            db.delete("entries", "id = ?", arrayOf(id))
        }

        fun clearEntries() {
            db.delete("entries", null, null)
        }

        fun putTombstone(id: String, deletedAt: Long) {
            val values = ContentValues().apply {
                put("id", id)
                put("deleted", deletedAt)
            }
            db.insertWithOnConflict("tombstones", null, values, SQLiteDatabase.CONFLICT_REPLACE)
                .also { if (it == -1L) throw SQLiteException("insert failed") }
        }

        fun removeTombstone(id: String) {
            db.delete("tombstones", "id = ?", arrayOf(id))
        }

        fun clearTombstones() {
            db.delete("tombstones", null, null)
        }

        fun removeMeta(key: String) {
            db.delete("meta", "key = ?", arrayOf(key))
        }

        fun putMeta(key: String, value: String) {
            val values = ContentValues().apply {
                put("key", key)
                put("value", value)
            }
            db.insertWithOnConflict("meta", null, values, SQLiteDatabase.CONFLICT_REPLACE)
                .also { if (it == -1L) throw SQLiteException("insert failed") }
        }
    }

    companion object {
        const val SCHEMA_VERSION = 2
        private const val COLUMNS = "id, date, bed, wake, rested, sleepy, note, created, updated"

        /** One bad row is skipped rather than breaking the whole log. */
        private fun readEntry(c: Cursor): SleepEntry? = try {
            SleepEntry(
                id = c.getString(0),
                date = LocalDate.ofEpochDay(c.getLong(1)),
                bed = c.getInt(2),
                wake = c.getInt(3),
                rested = if (c.isNull(4)) null else c.getInt(4),
                sleepy = if (c.isNull(5)) null else c.getInt(5),
                note = c.getString(6).orEmpty(),
                createdAt = c.getLong(7),
                updatedAt = c.getLong(8),
            ).takeIf { it.isValid() }
        } catch (e: Exception) {
            null
        }

        /** Reads whatever rows can still be read from a damaged database file. */
        fun salvage(file: File): Pair<List<SleepEntry>, Map<String, Long>> {
            val found = ArrayList<SleepEntry>()
            val removed = HashMap<String, Long>()
            fun read(query: String, row: (Cursor) -> Unit) {
                try {
                    // The no-op handler keeps the file exactly as it is.
                    SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READONLY) { }.use { db ->
                        db.rawQuery(query, null).use { c -> while (c.moveToNext()) row(c) }
                    }
                } catch (e: Exception) {
                    // Keep what was read before the damaged page.
                }
            }
            read("SELECT $COLUMNS FROM entries") { c -> readEntry(c)?.let(found::add) }
            read("SELECT id, deleted FROM tombstones") { c -> removed[c.getString(0)] = c.getLong(1) }
            return found to removed
        }
    }
}

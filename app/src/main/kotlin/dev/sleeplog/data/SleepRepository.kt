package dev.sleeplog.data

import android.content.Context
import android.database.sqlite.SQLiteDatabaseCorruptException
import android.util.Log
import dev.sleeplog.core.Accent
import dev.sleeplog.core.ENTRY_ORDER
import dev.sleeplog.core.Fmt
import dev.sleeplog.core.MergeResult
import dev.sleeplog.core.Settings
import dev.sleeplog.core.SleepEntry
import dev.sleeplog.core.mergeEntries
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.time.Clock
import java.time.LocalDateTime

data class AppData(
    /** Sorted chronologically. */
    val entries: List<SleepEntry>,
    val settings: Settings,
    val lastExportAt: Long?,
    /** Something the user should know about, e.g. that data was recovered. */
    val notice: String? = null,
)

sealed interface RepoState {
    data object Loading : RepoState
    data class Ready(val data: AppData) : RepoState
    data class Failed(val message: String) : RepoState
}

enum class ImportMode { MERGE, REPLACE }

/**
 * The only way to touch stored data. Every change is a single database transaction,
 * followed by a re-read from disk and an automatic snapshot.
 *
 * Work runs in [scope] (which outlives screens), one operation at a time, so a closing
 * screen can never cancel a half finished save.
 */
class SleepRepository @OptIn(ExperimentalCoroutinesApi::class) constructor(
    context: Context,
    private val scope: CoroutineScope,
    private val io: CoroutineDispatcher = Dispatchers.IO.limitedParallelism(1),
    private val clock: Clock = Clock.systemDefaultZone(),
    private val dbName: String = DB_NAME,
    backupDir: File = File(context.filesDir, "backups"),
) {
    private val context = context.applicationContext
    private val backups = BackupStore(backupDir)
    private val mutex = Mutex()
    private var db: SleepDatabase? = null

    private val _state = MutableStateFlow<RepoState>(RepoState.Loading)
    val state: StateFlow<RepoState> = _state.asStateFlow()

    private val data: AppData
        get() = (_state.value as? RepoState.Ready)?.data
            ?: throw IllegalStateException("данные ещё не загружены")

    fun load() {
        scope.launch(io) {
            mutex.withLock {
                if (_state.value is RepoState.Ready) return@withLock
                _state.value = RepoState.Loading
                _state.value = try {
                    RepoState.Ready(open())
                } catch (e: Exception) {
                    // Nothing is deleted here: the files stay as they are for the next attempt.
                    Log.e(TAG, "load failed", e)
                    closeDatabase()
                    RepoState.Failed(e.message ?: e.javaClass.simpleName)
                }
            }
        }
    }

    // region loading and recovery

    private fun open(): AppData {
        var database = SleepDatabase(context, dbName)
        var damaged: File? = null
        try {
            val healthy = database.isHealthy()
            if (!healthy || database.errorHandler.quarantined != null) {
                database.close()
                if (database.errorHandler.quarantined == null) database.errorHandler.quarantine()
                damaged = database.errorHandler.quarantined
                database = SleepDatabase(context, dbName)
            }
        } catch (e: Exception) {
            database.close()
            if (e is SQLiteDatabaseCorruptException && database.errorHandler.quarantined == null) {
                database.errorHandler.quarantine()
            }
            // Anything that is not corruption (full disk, newer schema…) leaves the files alone.
            damaged = database.errorHandler.quarantined ?: throw e
            database = SleepDatabase(context, dbName)
        }
        db = database

        if (damaged != null) return recover(database, damaged)

        val data = read(database, notice = null)
        if (KEY_INITIALIZED in database.loadMeta()) return data
        // A brand new database while snapshots exist: the old one vanished, or a recovery
        // was interrupted half way. Bring the log back.
        val snapshot = if (data.entries.isEmpty()) backups.latestAuto() else null
        if (snapshot != null && snapshot.entries.isNotEmpty()) {
            restoreInto(database, snapshot.entries, snapshot.settings)
            return read(
                database,
                "База не найдена — восстановлено из локального бэкапа: ${Fmt.records(snapshot.entries.size)}.",
            )
        }
        database.transaction { putMeta(KEY_INITIALIZED, "1") }
        return data
    }

    private fun recover(database: SleepDatabase, damaged: File): AppData {
        val snapshot = backups.latestAuto()
        val salvaged = SleepDatabase.salvage(damaged)
        val merged = mergeEntries(snapshot?.entries.orEmpty(), salvaged).entries
        restoreInto(database, merged, snapshot?.settings)
        val notice = "База данных была повреждена. Восстановлено: ${Fmt.records(merged.size)}. " +
            "Проверь последние дни. Повреждённый файл сохранён в памяти приложения."
        return read(database, notice)
    }

    private fun restoreInto(database: SleepDatabase, entries: List<SleepEntry>, settings: Settings?) {
        database.transaction {
            entries.forEach(::put)
            settings?.let { putSettings(it) }
            // Written in the same transaction: either the restore is complete or it is retried.
            putMeta(KEY_INITIALIZED, "1")
        }
    }

    private fun read(database: SleepDatabase, notice: String?): AppData {
        val meta = database.loadMeta()
        return AppData(
            entries = database.loadEntries().sortedWith(ENTRY_ORDER),
            settings = settingsFrom(meta),
            lastExportAt = meta[KEY_LAST_EXPORT]?.toLongOrNull(),
            notice = notice,
        )
    }

    // endregion

    // region changes

    /** Inserts a new record or replaces the one with the same id. */
    suspend fun save(entry: SleepEntry) = change {
        require(entry.isValid()) { "некорректная запись" }
        database().transaction { put(entry) }
    }

    suspend fun delete(id: String): SleepEntry? = change {
        val removed = data.entries.firstOrNull { it.id == id }
        database().transaction { delete(id) }
        removed
    }

    suspend fun updateSettings(transform: (Settings) -> Settings) = change {
        val next = transform(data.settings).sanitized()
        if (next != data.settings) database().transaction { putSettings(next) }
    }

    suspend fun importData(save: ParsedSave, mode: ImportMode, withSettings: Boolean): MergeResult = change {
        safetySnapshot("before-import")
        val result = when (mode) {
            ImportMode.MERGE -> mergeEntries(data.entries, save.entries)
            ImportMode.REPLACE -> MergeResult(save.entries, save.entries.size, 0, 0)
        }
        database().transaction {
            clearEntries()
            result.entries.forEach(::put)
            if (withSettings) save.settings?.let { putSettings(it) }
        }
        result
    }

    suspend fun restoreBackup(name: String): Int = change {
        val snapshot = backups.read(name) ?: throw SaveFileException("бэкап не читается")
        safetySnapshot("before-restore")
        database().transaction {
            clearEntries()
            snapshot.entries.forEach(::put)
            snapshot.settings?.let { putSettings(it) }
        }
        snapshot.entries.size
    }

    suspend fun deleteAll() = change {
        safetySnapshot("before-delete-all")
        database().transaction { clearEntries() }
    }

    suspend fun markExported() = change {
        database().transaction { putMeta(KEY_LAST_EXPORT, clock.millis().toString()) }
    }

    fun dismissNotice() {
        scope.launch(io) {
            mutex.withLock {
                val ready = _state.value as? RepoState.Ready ?: return@withLock
                _state.value = RepoState.Ready(ready.data.copy(notice = null))
            }
        }
    }

    // endregion

    suspend fun listBackups(): List<BackupInfo> = locked { backups.list() }

    suspend fun exportJson(): Pair<String, Int> = locked {
        SaveFile.encode(data.entries, data.settings, now()) to data.entries.size
    }

    suspend fun exportCsv(): Pair<String, Int> = locked {
        SaveFile.encodeCsv(data.entries) to data.entries.size
    }

    /** Releases the database file (used by tests). */
    suspend fun close() = locked {
        closeDatabase()
        _state.value = RepoState.Loading
    }

    private suspend fun <T> locked(block: () -> T): T =
        scope.async(io) { mutex.withLock { block() } }.await()

    /** A write: run it, publish what is really on disk, then snapshot it. */
    private suspend fun <T> change(block: () -> T): T = locked {
        val before = data
        val result: T
        val after: AppData
        try {
            result = block()
            after = read(database(), before.notice)
            // Android may report damage without throwing and reopen an empty file.
            if (database().errorHandler.quarantined != null) throw SQLiteDatabaseCorruptException()
        } catch (e: Exception) {
            if (healIfDamaged(e)) {
                throw IllegalStateException("база была повреждена и восстановлена — проверь данные и повтори", e)
            }
            throw e
        }
        _state.value = RepoState.Ready(after)
        // Settings-only or export-mark changes still refresh the snapshot; it is cheap.
        try {
            backups.writeAuto(SaveFile.encode(after.entries, after.settings, now()), now())
        } catch (e: Exception) {
            // The save itself succeeded; only tell the user that the extra copy failed.
            Log.e(TAG, "auto backup failed", e)
            _state.value = RepoState.Ready(
                after.copy(notice = "Запись сохранена, но локальный бэкап не удался: ${e.message}"),
            )
        }
        result
    }

    /** Damage found while the app was running: recover right away, before anything is overwritten. */
    private fun healIfDamaged(cause: Exception): Boolean {
        val current = db ?: return false
        if (current.errorHandler.quarantined == null && cause is SQLiteDatabaseCorruptException) {
            current.close()
            current.errorHandler.quarantine()
        }
        val damaged = current.errorHandler.quarantined ?: return false
        current.close()
        val fresh = SleepDatabase(context, dbName)
        db = fresh
        _state.value = RepoState.Ready(recover(fresh, damaged))
        return true
    }

    /** Taken before destructive operations. If it cannot be written, the operation is aborted. */
    private fun safetySnapshot(reason: String) {
        val current = data
        if (current.entries.isEmpty()) return
        backups.writeSafety(SaveFile.encode(current.entries, current.settings, now()), reason, now())
    }

    private fun database(): SleepDatabase = db ?: throw IllegalStateException("база не открыта")

    private fun closeDatabase() {
        db?.close()
        db = null
    }

    private fun now(): LocalDateTime = LocalDateTime.now(clock)

    private fun SleepDatabase.Writer.putSettings(s: Settings) {
        putMeta("targetBed", s.targetBed.toString())
        putMeta("targetWake", s.targetWake.toString())
        putMeta("accent", s.accent.key)
        putMeta("haptics", s.haptics.toString())
        putMeta("animations", s.animations.toString())
        putMeta("minuteStep", s.minuteStep.toString())
    }

    private fun settingsFrom(meta: Map<String, String>): Settings {
        val d = Settings()
        return Settings(
            targetBed = meta["targetBed"]?.toIntOrNull() ?: d.targetBed,
            targetWake = meta["targetWake"]?.toIntOrNull() ?: d.targetWake,
            accent = Accent.fromKey(meta["accent"]),
            haptics = meta["haptics"]?.toBooleanStrictOrNull() ?: d.haptics,
            animations = meta["animations"]?.toBooleanStrictOrNull() ?: d.animations,
            minuteStep = meta["minuteStep"]?.toIntOrNull() ?: d.minuteStep,
        ).sanitized()
    }

    companion object {
        const val DB_NAME = "sleeplog.db"
        private const val KEY_LAST_EXPORT = "lastExportAt"
        private const val KEY_INITIALIZED = "initialized"
        private const val TAG = "sleeplog"
    }
}

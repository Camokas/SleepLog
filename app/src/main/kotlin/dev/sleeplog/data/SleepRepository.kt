package dev.sleeplog.data

import android.content.Context
import android.database.sqlite.SQLiteDatabaseCorruptException
import android.util.Log
import dev.sleeplog.core.Accent
import dev.sleeplog.core.Changes
import dev.sleeplog.core.ENTRY_ORDER
import dev.sleeplog.core.Fmt
import dev.sleeplog.core.Goal
import dev.sleeplog.core.MergeResult
import dev.sleeplog.core.Settings
import dev.sleeplog.core.SleepEntry
import dev.sleeplog.core.SyncData
import dev.sleeplog.core.diff
import dev.sleeplog.core.mergeEntries
import dev.sleeplog.core.mergeSync
import dev.sleeplog.core.needsConfirmation
import dev.sleeplog.core.prioritize
import dev.sleeplog.core.sameContent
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
    /** Remembered deletions, id → time. */
    val deleted: Map<String, Long> = emptyMap(),
    val goalUpdatedAt: Long = 0,
) {
    val syncData: SyncData
        get() = SyncData(entries, deleted, Goal(settings.targetBed, settings.targetWake, goalUpdatedAt))
}

sealed interface RepoState {
    data object Loading : RepoState
    data class Ready(val data: AppData) : RepoState
    data class Failed(val message: String) : RepoState
}

enum class ImportMode { MERGE, REPLACE }

/** How to settle a synchronisation the user was asked about. */
enum class SyncChoice {
    /** Apply the normal merge. */
    MERGE,
    /** Where the two disagree, this phone wins. */
    PHONE,
    /** Where the two disagree, the cloud wins. */
    CLOUD,
}

sealed interface SyncApply {
    /** Local data now equals [merged]; [local] and [cloud] say what changed on each side. */
    data class Applied(val merged: SyncData, val settings: Settings, val local: Changes, val cloud: Changes) : SyncApply

    /** Too much would be overwritten or removed; nothing was changed. */
    data class NeedsConfirmation(val local: Changes, val cloud: Changes) : SyncApply
}

/** What the last successful synchronisation saw. */
data class SyncMark(
    val rev: String?,
    val etag: String?,
    val fingerprint: String?,
    val at: Long?,
)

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
            restoreInto(database, snapshot.syncData(), snapshot.settings)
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
        val (entries, removed) = SleepDatabase.salvage(damaged)
        val merged = mergeSync(snapshot?.syncData() ?: SyncData(emptyList()), SyncData(entries, removed))
        restoreInto(database, merged, snapshot?.settings)
        val notice = "База данных была повреждена. Восстановлено: ${Fmt.records(merged.entries.size)}. " +
            "Проверь последние дни. Повреждённый файл сохранён в памяти приложения."
        return read(database, notice)
    }

    private fun ParsedSave.syncData(): SyncData = SyncData(
        entries,
        deleted,
        settings?.let { Goal(it.targetBed, it.targetWake, goalUpdatedAt) },
    )

    private fun restoreInto(database: SleepDatabase, restored: SyncData, settings: Settings?) {
        database.transaction {
            restored.entries.forEach(::put)
            restored.deleted.forEach { (id, at) -> putTombstone(id, at) }
            settings?.let { putSettings(it) }
            restored.goal?.let { putMeta(KEY_GOAL_STAMP, it.updatedAt.toString()) }
            // Written in the same transaction: either the restore is complete or it is retried.
            putMeta(KEY_INITIALIZED, "1")
        }
    }

    private fun read(database: SleepDatabase, notice: String?): AppData {
        val meta = database.loadMeta()
        val settings = settingsFrom(meta)
        val defaults = Settings()
        // Version 1.0 did not record when the goal was set; a chosen one still beats the default.
        val untouched = settings.targetBed == defaults.targetBed && settings.targetWake == defaults.targetWake
        return AppData(
            entries = database.loadEntries().sortedWith(ENTRY_ORDER),
            settings = settings,
            lastExportAt = meta[KEY_LAST_EXPORT]?.toLongOrNull(),
            notice = notice,
            deleted = database.loadTombstones(),
            goalUpdatedAt = meta[KEY_GOAL_STAMP]?.toLongOrNull() ?: if (untouched) 0L else 1L,
        )
    }

    // endregion

    // region changes

    /**
     * Inserts a new record or replaces the one with the same id. The saved version is always
     * marked newer than anything known about that id, even if the phone's clock is behind.
     */
    suspend fun save(entry: SleepEntry) = change {
        require(entry.isValid()) { "некорректная запись" }
        val known = maxOf(
            data.entries.firstOrNull { it.id == entry.id }?.updatedAt ?: 0L,
            data.deleted[entry.id] ?: 0L,
        )
        val stamped = if (entry.updatedAt <= known) entry.copy(updatedAt = known + 1) else entry
        database().transaction {
            put(stamped)
            removeTombstone(stamped.id)
        }
    }

    suspend fun delete(id: String): SleepEntry? = change {
        val removed = data.entries.firstOrNull { it.id == id }
        if (removed != null) {
            database().transaction {
                delete(id)
                putTombstone(id, maxOf(clock.millis(), removed.updatedAt))
            }
        }
        removed
    }

    suspend fun updateSettings(transform: (Settings) -> Settings) = change {
        val current = data.settings
        val next = transform(current).sanitized()
        if (next != current) {
            database().transaction {
                putSettings(next)
                stampGoalIfChanged(current, next)
            }
        }
    }

    suspend fun importData(save: ParsedSave, mode: ImportMode, withSettings: Boolean): MergeResult = change {
        safetySnapshot("before-import")
        val settings = if (withSettings) save.settings else null
        when (mode) {
            ImportMode.MERGE -> {
                val now = clock.millis()
                // Importing is a deliberate act: records deleted earlier come back.
                val incoming = save.entries.map { e ->
                    val removedAt = data.deleted[e.id]
                    if (removedAt != null && removedAt >= e.updatedAt) {
                        e.copy(updatedAt = maxOf(now, removedAt + 1))
                    } else e
                }
                val result = mergeEntries(data.entries, incoming)
                val kept = result.entries.mapTo(HashSet()) { it.id }
                val replaced = data.entries.filter { it.id !in kept }
                val current = data.settings
                database().transaction {
                    clearEntries()
                    result.entries.forEach {
                        put(it)
                        removeTombstone(it.id)
                    }
                    replaced.forEach { putTombstone(it.id, it.updatedAt) }
                    settings?.let {
                        putSettings(it)
                        stampGoalIfChanged(current, it)
                    }
                }
                result
            }
            ImportMode.REPLACE -> {
                replaceAll(save.entries, settings)
                MergeResult(save.entries, save.entries.size, 0, 0)
            }
        }
    }

    suspend fun restoreBackup(name: String): Int = change {
        val snapshot = backups.read(name) ?: throw SaveFileException("бэкап не читается")
        safetySnapshot("before-restore")
        replaceAll(snapshot.entries, snapshot.settings)
        snapshot.entries.size
    }

    /**
     * Makes the log equal to [entries]. Everything that differs is marked as changed or
     * deleted just now, so that synchronisation carries the choice to other devices
     * instead of quietly undoing it.
     */
    private fun replaceAll(entries: List<SleepEntry>, settings: Settings?) {
        val now = clock.millis()
        val current = data
        val old = current.entries.associateBy { it.id }
        val stamped = entries.map { e ->
            val before = old[e.id]
            if (before != null && sameContent(before, e)) {
                before
            } else {
                val known = maxOf(before?.updatedAt ?: 0L, current.deleted[e.id] ?: 0L, e.updatedAt)
                e.copy(updatedAt = maxOf(now, known + 1))
            }
        }
        val kept = stamped.mapTo(HashSet()) { it.id }
        database().transaction {
            clearEntries()
            stamped.forEach {
                put(it)
                removeTombstone(it.id)
            }
            current.entries.filter { it.id !in kept }
                .forEach { putTombstone(it.id, maxOf(now, it.updatedAt)) }
            settings?.let {
                putSettings(it)
                stampGoalIfChanged(current.settings, it)
            }
        }
    }

    suspend fun deleteAll() = change {
        safetySnapshot("before-delete-all")
        val now = clock.millis()
        val current = data.entries
        database().transaction {
            clearEntries()
            current.forEach { putTombstone(it.id, maxOf(now, it.updatedAt)) }
        }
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

    // region synchronisation

    /** What would be sent to the cloud right now, with the settings that travel along. */
    suspend fun syncSnapshot(): Pair<SyncData, Settings> = locked { data.syncData to data.settings }

    /**
     * Merges the cloud copy into the log. Reading the current data, deciding and writing
     * happen under one lock, so an edit made while the file was downloading is not lost.
     * Without a [choice] nothing is touched when too much would be overwritten or removed.
     */
    suspend fun applySync(remote: SyncData, choice: SyncChoice?): SyncApply = locked {
        val before = data
        val local = before.syncData
        val mine = if (choice == SyncChoice.PHONE) prioritize(local, remote) else local
        val theirs = if (choice == SyncChoice.CLOUD) prioritize(remote, local) else remote
        val merged = mergeSync(mine, theirs)
        val localChanges = diff(local.entries, merged.entries)
        val cloudChanges = diff(remote.entries, merged.entries)
        if (choice == null &&
            (needsConfirmation(localChanges, local.entries.size) ||
                needsConfirmation(cloudChanges, remote.entries.size))
        ) {
            return@locked SyncApply.NeedsConfirmation(localChanges, cloudChanges)
        }
        if (merged.fingerprint() != local.fingerprint()) {
            commit {
                if (localChanges.destructive > 0) {
                    backups.writeSync(encode(data), now())
                }
                database().transaction {
                    clearEntries()
                    merged.entries.forEach(::put)
                    clearTombstones()
                    merged.deleted.forEach { (id, at) -> putTombstone(id, at) }
                    merged.goal?.let { goal ->
                        putMeta("targetBed", goal.bed.toString())
                        putMeta("targetWake", goal.wake.toString())
                        putMeta(KEY_GOAL_STAMP, goal.updatedAt.toString())
                    }
                }
            }
        }
        SyncApply.Applied(merged, data.settings, localChanges, cloudChanges)
    }

    suspend fun syncMark(): SyncMark = locked {
        val meta = database().loadMeta()
        SyncMark(
            rev = meta[KEY_SYNC_REV],
            etag = meta[KEY_SYNC_ETAG],
            fingerprint = meta[KEY_SYNC_FINGERPRINT],
            at = meta[KEY_SYNC_AT]?.toLongOrNull(),
        )
    }

    /** Bookkeeping only: it does not touch records, so no snapshot is made. */
    suspend fun setSyncMark(mark: SyncMark?) = locked {
        database().transaction {
            fun set(key: String, value: String?) = if (value == null) removeMeta(key) else putMeta(key, value)
            set(KEY_SYNC_REV, mark?.rev)
            set(KEY_SYNC_ETAG, mark?.etag)
            set(KEY_SYNC_FINGERPRINT, mark?.fingerprint)
            set(KEY_SYNC_AT, mark?.at?.toString())
        }
    }

    // endregion

    suspend fun listBackups(): List<BackupInfo> = locked { backups.list() }

    suspend fun exportJson(): Pair<String, Int> = locked { encode(data) to data.entries.size }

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
    private suspend fun <T> change(block: () -> T): T = locked { commit(block) }

    /** The body of [change]; the caller already holds the lock. */
    private fun <T> commit(block: () -> T): T {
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
            backups.writeAuto(encode(after), now())
        } catch (e: Exception) {
            // The save itself succeeded; only tell the user that the extra copy failed.
            Log.e(TAG, "auto backup failed", e)
            _state.value = RepoState.Ready(
                after.copy(notice = "Запись сохранена, но локальный бэкап не удался: ${e.message}"),
            )
        }
        return result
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
        backups.writeSafety(encode(current), reason, now())
    }

    private fun encode(data: AppData): String =
        SaveFile.encode(data.entries, data.settings, now(), data.deleted, data.goalUpdatedAt)

    private fun database(): SleepDatabase = db ?: throw IllegalStateException("база не открыта")

    private fun closeDatabase() {
        db?.close()
        db = null
    }

    private fun now(): LocalDateTime = LocalDateTime.now(clock)

    private fun SleepDatabase.Writer.stampGoalIfChanged(old: Settings, new: Settings) {
        if (old.targetBed != new.targetBed || old.targetWake != new.targetWake) {
            putMeta(KEY_GOAL_STAMP, maxOf(clock.millis(), data.goalUpdatedAt + 1).toString())
        }
    }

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
        private const val KEY_GOAL_STAMP = "goalStamp"
        private const val KEY_SYNC_REV = "sync.rev"
        private const val KEY_SYNC_ETAG = "sync.etag"
        private const val KEY_SYNC_FINGERPRINT = "sync.fingerprint"
        private const val KEY_SYNC_AT = "sync.at"
        private const val TAG = "sleeplog"
    }
}

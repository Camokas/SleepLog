package dev.sleeplog

import android.app.Application
import android.net.Uri
import androidx.compose.runtime.Immutable
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import dev.sleeplog.core.Day
import dev.sleeplog.core.Fmt
import dev.sleeplog.core.HomeSummary
import dev.sleeplog.core.MergeResult
import dev.sleeplog.core.Report
import dev.sleeplog.core.ReportWindow
import dev.sleeplog.core.Settings
import dev.sleeplog.core.SleepEntry
import dev.sleeplog.core.buildHome
import dev.sleeplog.core.buildReport
import dev.sleeplog.core.groupDays
import dev.sleeplog.core.mergeEntries
import dev.sleeplog.data.AppData
import dev.sleeplog.data.BackupInfo
import dev.sleeplog.data.ImportMode
import dev.sleeplog.data.ParsedSave
import dev.sleeplog.data.RepoState
import dev.sleeplog.data.SaveFile
import dev.sleeplog.data.SaveFileException
import dev.sleeplog.data.SleepRepository
import dev.sleeplog.data.SyncChoice
import dev.sleeplog.sync.SyncManager
import dev.sleeplog.sync.SyncStatus
import dev.sleeplog.update.UpdateManager
import dev.sleeplog.update.UpdateStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.time.Clock
import java.time.LocalDate
import java.time.LocalDateTime

/** One line (or block) of the history screen. */
@Immutable
sealed interface LogRow {
    val key: String

    data class Month(
        override val key: String,
        val title: String,
        val nights: Int,
        val avgDuration: Int,
        val avgRested: Double?,
    ) : LogRow

    data class Item(
        val entry: SleepEntry,
        val isNap: Boolean,
    ) : LogRow {
        // Prefixed: an id from an imported file must not collide with other row keys.
        override val key: String get() = "e:${entry.id}"
    }

    /** Days without a record between two logged days. */
    data class Gap(val from: LocalDate, val days: Int) : LogRow {
        override val key: String get() = "gap-$from"
    }
}

@Immutable
data class ReadyState(
    val data: AppData,
    val today: LocalDate,
    val days: List<Day>,
    val byId: Map<String, SleepEntry>,
    val byDate: Map<LocalDate, Day>,
    val home: HomeSummary,
    /** Newest first. */
    val log: List<LogRow>,
) {
    val settings: Settings get() = data.settings
}

sealed interface UiState {
    data object Loading : UiState
    data class Failed(val message: String) : UiState
    data class Ready(val state: ReadyState) : UiState
}

data class Toast(
    val id: Long,
    val text: String,
    val isError: Boolean = false,
    val action: String? = null,
    val onAction: (() -> Unit)? = null,
)

/** A parsed file waiting for the user to confirm the import. */
data class ImportPreview(
    val save: ParsedSave,
    /** What a merge would do, computed in advance. */
    val merge: MergeResult,
    val currentCount: Int,
)

class SleepViewModel(
    app: Application,
    private val repo: SleepRepository,
    private val clock: Clock,
    private val compute: CoroutineDispatcher,
    private val io: CoroutineDispatcher,
    private val sync: SyncManager,
    private val updates: UpdateManager,
) : AndroidViewModel(app) {

    @Suppress("unused") // used by the default ViewModel factory
    constructor(app: Application) : this(
        app,
        (app as SleepApp).repository,
        DeviceClock,
        Dispatchers.Default,
        Dispatchers.IO,
        app.sync,
        app.updates,
    )

    private data class Moment(val date: LocalDate, val hour: Int)

    private val moment = MutableStateFlow(currentMoment())

    val ui: StateFlow<UiState> = combine(repo.state, moment) { state, now ->
        when (state) {
            RepoState.Loading -> UiState.Loading
            is RepoState.Failed -> UiState.Failed(state.message)
            is RepoState.Ready -> UiState.Ready(buildState(state.data, now))
        }
    }.flowOn(compute).stateIn(viewModelScope, SharingStarted.Eagerly, UiState.Loading)

    private val reportWindow = MutableStateFlow(ReportWindow.D30)
    val window: StateFlow<ReportWindow> = reportWindow.asStateFlow()

    /** Computed lazily: only while the report screen is on screen. */
    val report: StateFlow<Report?> = combine(
        ui.map { (it as? UiState.Ready)?.state }.filterNotNull().distinctUntilChanged(),
        reportWindow,
    ) { state, w ->
        buildReport(state.days, state.settings, state.today, w)
    }.flowOn(compute).stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    private val _toast = MutableStateFlow<Toast?>(null)
    val toast: StateFlow<Toast?> = _toast.asStateFlow()

    private val _importPreview = MutableStateFlow<ImportPreview?>(null)
    val importPreview: StateFlow<ImportPreview?> = _importPreview.asStateFlow()

    private val _backups = MutableStateFlow<List<BackupInfo>?>(null)
    val backups: StateFlow<List<BackupInfo>?> = _backups.asStateFlow()

    /** True while a file is being written or read. */
    private val _busy = MutableStateFlow(false)
    val busy: StateFlow<Boolean> = _busy.asStateFlow()

    private var toastCounter = 0L

    val syncStatus: StateFlow<SyncStatus> = sync.status
    val updateStatus: StateFlow<UpdateStatus> = updates.status

    init {
        repo.load()
        viewModelScope.launch { sync.events.collect { show(it) } }
    }

    /** The app is in front of the user: look at the date, the cloud and for a new version. */
    fun onForeground() {
        refreshClock()
        sync.onForeground()
        updates.onForeground()
    }

    fun onBackground() = sync.onBackground()

    /** Called when the app comes back to the foreground: the date may have changed. */
    fun refreshClock() {
        moment.value = currentMoment()
    }

    fun retryLoad() = repo.load()

    fun setReportWindow(w: ReportWindow) {
        reportWindow.value = w
    }

    fun nowMinute(): Int = LocalDateTime.now(clock).let { it.hour * 60 + it.minute }

    private fun currentMoment(): Moment {
        val now = LocalDateTime.now(clock)
        return Moment(now.toLocalDate(), now.hour)
    }

    private fun buildState(data: AppData, now: Moment): ReadyState {
        val days = groupDays(data.entries)
        return ReadyState(
            data = data,
            today = now.date,
            days = days,
            byId = data.entries.associateBy { it.id },
            byDate = days.associateBy { it.date },
            home = buildHome(days, data.settings, now.date, now.hour, data.lastExportAt),
            log = buildLog(days),
        )
    }

    // region records

    /**
     * Saves a new or edited record; saving the same id twice never creates a duplicate.
     * [onResult] gets true only when the record is safely stored.
     */
    fun save(draft: SleepEntry, onResult: (Boolean) -> Unit) {
        viewModelScope.launch {
            val saved = try {
                val now = clock.millis()
                val old = (ui.value as? UiState.Ready)?.state?.byId?.get(draft.id)
                val entry = draft.copy(
                    note = draft.note.trim(),
                    createdAt = old?.createdAt ?: now,
                    updatedAt = now,
                )
                repo.save(entry)
                sync.onLocalChange()
                show("saved ✓  ${Fmt.dayMonth(entry.date)} · ${Fmt.duration(entry.duration)}")
                true
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                show("error: не удалось сохранить — ${e.message ?: e.javaClass.simpleName}", isError = true)
                false
            }
            onResult(saved)
        }
    }

    fun setSleepy(entry: SleepEntry, value: Int) = run("не удалось сохранить") {
        // Re-read the latest version so nothing edited meanwhile is lost.
        val latest = (ui.value as? UiState.Ready)?.state?.byId?.get(entry.id) ?: return@run
        repo.save(latest.copy(sleepy = value, updatedAt = clock.millis()))
        sync.onLocalChange()
        show("сонливость $value/10 записана", action = "undo") {
            run("не удалось отменить") {
                repo.save(latest.copy(updatedAt = clock.millis()))
                sync.onLocalChange()
            }
        }
    }

    fun delete(id: String) = run("не удалось удалить") {
        val removed = repo.delete(id) ?: return@run
        sync.onLocalChange()
        show("rm ${Fmt.dayMonth(removed.date)} — удалено", action = "undo") {
            run("не удалось вернуть") {
                repo.save(removed.copy(updatedAt = clock.millis()))
                sync.onLocalChange()
            }
        }
    }

    fun updateSettings(transform: (Settings) -> Settings) = run("настройка не сохранилась") {
        repo.updateSettings(transform)
        // Only the sleep goal travels between devices; the rest stays on this phone.
        sync.onLocalChange()
    }

    fun dismissNotice() = repo.dismissNotice()

    // endregion

    // region synchronisation and updates

    /** [open] receives the Dropbox page to show in the browser. */
    fun startSignIn(appKey: String, open: (String) -> Unit) {
        viewModelScope.launch { sync.startSignIn(appKey)?.let(open) }
    }

    fun finishSignIn(code: String, password: String) {
        viewModelScope.launch {
            if (sync.finishSignIn(code, password)) show("Dropbox подключён ✓")
        }
    }

    fun usePassword(password: String) = sync.usePassword(password)

    fun changePassword(password: String) = sync.changePassword(password)

    fun removePassword() = sync.removePassword()

    fun encryptAgain() = sync.encryptAgain()

    fun startOver(password: String?) = sync.startOver(password)

    fun cancelSignIn() = sync.cancelSignIn()

    fun disconnectDropbox() {
        sync.disconnect()
        show("Dropbox отключён, записи остались на телефоне")
    }

    fun syncNow() = sync.request()

    fun answerSync(choice: SyncChoice) = sync.answer(choice)

    fun overwriteCloud() = sync.overwriteCloud()

    fun setAutoSync(enabled: Boolean) = sync.setAuto(enabled)

    fun checkUpdates() = updates.check()

    fun setAutoUpdate(enabled: Boolean) = updates.setAuto(enabled)

    fun hideUpdate() = updates.hide()

    // endregion

    // region files

    fun exportTo(uri: Uri) = fileTask("export не удался") {
        val (text, count) = repo.exportJson()
        writeText(uri, text)
        // Read it back: a backup that was never checked is not a backup.
        val verified = try {
            withContext(io) { SaveFile.decode(readText(uri)) }.entries.size == count
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            false
        }
        if (!verified) {
            throw IOException("файл записан, но проверка не прошла. Сохрани ещё раз, например в «Загрузки»")
        }
        repo.markExported()
        show("export ✓  ${Fmt.records(count)}, файл проверен")
    }

    fun exportCsvTo(uri: Uri) = fileTask("export не удался") {
        val (text, count) = repo.exportCsv()
        writeText(uri, text)
        show("csv ✓  ${Fmt.records(count)}")
    }

    fun prepareImport(uri: Uri) = fileTask("import не удался") {
        val save = withContext(io) { SaveFile.decode(readText(uri)) }
        val current = (ui.value as? UiState.Ready)?.state?.data?.entries.orEmpty()
        val merge = withContext(compute) { mergeEntries(current, save.entries) }
        _importPreview.value = ImportPreview(save, merge, current.size)
    }

    fun cancelImport() {
        _importPreview.value = null
    }

    fun confirmImport(mode: ImportMode, withSettings: Boolean) {
        val preview = _importPreview.value ?: return
        _importPreview.value = null
        fileTask("import не удался") {
            val result = repo.importData(preview.save, mode, withSettings)
            sync.onLocalChange()
            show(
                if (mode == ImportMode.MERGE) {
                    "import ✓  +${result.added} новых, ${result.updated} обновлено"
                } else "import ✓  теперь ${Fmt.records(result.entries.size)}",
            )
        }
    }

    fun openBackups() = fileTask("не удалось прочитать бэкапы") {
        _backups.value = repo.listBackups()
    }

    fun closeBackups() {
        _backups.value = null
    }

    fun restoreBackup(name: String) {
        _backups.value = null
        fileTask("не удалось восстановить") {
            val count = repo.restoreBackup(name)
            sync.onLocalChange()
            show("restore ✓  ${Fmt.records(count)}")
        }
    }

    fun deleteAll() = fileTask("не удалось удалить") {
        repo.deleteAll()
        sync.onLocalChange()
        show("все записи удалены (копия есть в локальных бэкапах)")
    }

    private suspend fun writeText(uri: Uri, text: String) = withContext(io) {
        val resolver = getApplication<Application>().contentResolver
        // "wt" truncates: overwriting a longer file must not leave its old tail behind.
        val stream = resolver.openOutputStream(uri, "wt") ?: throw IOException("файл недоступен")
        stream.use {
            it.write(text.toByteArray(Charsets.UTF_8))
            it.flush()
        }
    }

    private fun readText(uri: Uri): String {
        val resolver = getApplication<Application>().contentResolver
        val stream = resolver.openInputStream(uri) ?: throw IOException("файл недоступен")
        stream.use { input ->
            val out = ByteArrayOutputStream()
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                out.write(buffer, 0, n)
                if (out.size() > MAX_FILE_BYTES) throw SaveFileException("файл слишком большой для сохранения SleepLog")
            }
            return out.toString("UTF-8")
        }
    }

    // endregion

    fun show(text: String, isError: Boolean = false, action: String? = null, onAction: (() -> Unit)? = null) {
        _toast.value = Toast(++toastCounter, text, isError, action, onAction)
    }

    fun toastShown(id: Long) {
        _toast.update { if (it?.id == id) null else it }
    }

    /** Every failure ends up as a message on screen, never as a crash. */
    private fun run(failure: String, block: suspend () -> Unit) {
        viewModelScope.launch {
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                show("error: $failure — ${e.message ?: e.javaClass.simpleName}", isError = true)
            }
        }
    }

    private fun fileTask(failure: String, block: suspend () -> Unit) {
        if (_busy.value) return
        _busy.value = true
        run(failure) {
            try {
                block()
            } finally {
                _busy.value = false
            }
        }
    }

    private companion object {
        const val MAX_FILE_BYTES = 20 * 1024 * 1024
    }
}

/** History rows, newest first, with month headers and gap markers. */
internal fun buildLog(days: List<Day>): List<LogRow> {
    if (days.isEmpty()) return emptyList()
    val rows = ArrayList<LogRow>(days.size + days.size / 20)
    val months = days.groupBy { it.date.withDayOfMonth(1) }
    var newer: LocalDate? = null
    for (i in days.indices.reversed()) {
        val day = days[i]
        val monthStart = day.date.withDayOfMonth(1)
        if (newer != null) {
            val missed = (newer.toEpochDay() - day.date.toEpochDay() - 1).toInt()
            if (missed > 0) rows.add(LogRow.Gap(day.date.plusDays(1), missed))
        }
        if (newer == null || newer.withDayOfMonth(1) != monthStart) {
            val group = months.getValue(monthStart)
            val rated = group.mapNotNull { it.rested }
            rows.add(
                LogRow.Month(
                    key = "month-$monthStart",
                    title = Fmt.month(monthStart),
                    nights = group.size,
                    avgDuration = group.sumOf { it.total } / group.size,
                    avgRested = if (rated.isEmpty()) null else rated.average(),
                ),
            )
        }
        for (e in day.entries.asReversed()) rows.add(LogRow.Item(e, isNap = e.id != day.main.id))
        newer = day.date
    }
    return rows
}

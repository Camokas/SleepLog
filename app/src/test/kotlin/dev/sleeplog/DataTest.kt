package dev.sleeplog

import android.app.Application
import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import dev.sleeplog.core.Accent
import dev.sleeplog.core.Settings
import dev.sleeplog.data.BackupKind
import dev.sleeplog.data.BackupStore
import dev.sleeplog.data.ImportMode
import dev.sleeplog.data.RepoState
import dev.sleeplog.data.SaveFile
import dev.sleeplog.data.SaveFileException
import dev.sleeplog.data.SleepRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.io.RandomAccessFile
import java.time.Clock
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneOffset

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class DataTest {
    private val context: Application = ApplicationProvider.getApplicationContext()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val backupDir by lazy { File(context.filesDir, "backups") }
    private var clock = Clock.fixed(Instant.parse("2026-11-29T10:00:00Z"), ZoneOffset.UTC)
    private val open = ArrayList<SleepRepository>()

    @Before
    fun clean() {
        context.deleteDatabase(SleepRepository.DB_NAME)
        backupDir.deleteRecursively()
    }

    @After
    fun close() {
        runBlocking { open.forEach { it.close() } }
        scope.cancel()
    }

    private fun repository(clock: Clock = this.clock) =
        SleepRepository(context, scope, clock = clock).also { open.add(it) }

    private fun ready(repo: SleepRepository) = runBlocking {
        repo.load()
        val state = withTimeout(15_000) { repo.state.first { it !is RepoState.Loading } }
        if (state is RepoState.Failed) fail("load failed: ${state.message}")
        (state as RepoState.Ready).data
    }

    private fun data(repo: SleepRepository) = (repo.state.value as RepoState.Ready).data

    private fun restart(old: SleepRepository): SleepRepository {
        runBlocking { old.close() }
        open.remove(old)
        return repository()
    }

    @Test
    fun savedRecordsSurviveRestart() = runBlocking {
        val repo = repository()
        assertTrue(ready(repo).entries.isEmpty())
        val night = entry(TODAY, hm(23, 42), hm(7, 3), rested = 0, sleepy = null, note = "тест \"кавычки\" 😴\nвторая строка")
        repo.save(night)
        repo.save(entry(TODAY.minusDays(1), rested = null, sleepy = 10))
        repo.updateSettings { it.copy(targetBed = hm(0, 30), accent = Accent.AMBER, haptics = false) }

        val again = ready(restart(repo))
        assertEquals(2, again.entries.size)
        assertEquals(night, again.entries.last())
        assertEquals(0, again.entries.last().rested)
        assertNull(again.entries.first().rested)
        assertEquals(hm(0, 30), again.settings.targetBed)
        assertEquals(Accent.AMBER, again.settings.accent)
        assertEquals(false, again.settings.haptics)
        assertNull(again.notice)
    }

    @Test
    fun editingAndDeleting() = runBlocking {
        val repo = repository()
        ready(repo)
        val night = entry(id = "x")
        repo.save(night)
        repo.save(night.copy(rested = 6))
        repo.save(night.copy(rested = 6))
        assertEquals(1, data(repo).entries.size)
        assertEquals(6, data(repo).entries.single().rested)
        assertEquals("x", repo.delete("x")!!.id)
        assertNull(repo.delete("x"))
        assertTrue(ready(restart(repo)).entries.isEmpty())
    }

    @Test
    fun invalidRecordIsRejectedAndNothingChanges() = runBlocking {
        val repo = repository()
        ready(repo)
        repo.save(entry(id = "ok"))
        try {
            repo.save(entry(id = "bad", bed = 100, wake = 100))
            fail("must not save")
        } catch (e: IllegalArgumentException) {
            // expected
        }
        assertEquals(listOf("ok"), data(repo).entries.map { it.id })
    }

    @Test
    fun everyChangeLeavesASnapshot() = runBlocking {
        val repo = repository()
        ready(repo)
        repo.save(entry(id = "a"))
        repo.save(entry(TODAY.minusDays(1), id = "b"))
        val store = BackupStore(backupDir)
        assertEquals(2, store.latestAuto()!!.entries.size)
        assertEquals(1, store.list().size)
        assertTrue(backupDir.listFiles()!!.none { it.name.endsWith(".tmp") })
    }

    @Test
    fun snapshotsRotate() {
        val store = BackupStore(backupDir)
        val json = SaveFile.encode(listOf(entry()), Settings())
        val start = LocalDateTime.of(2026, 1, 1, 12, 0)
        repeat(40) { store.writeAuto(json, start.plusDays(it.toLong())) }
        repeat(30) { store.writeSafety(json, "before-import", start.plusMinutes(it.toLong())) }
        val list = store.list()
        assertEquals(BackupStore.KEEP_AUTO, list.count { it.kind == BackupKind.AUTO })
        assertEquals(BackupStore.KEEP_SAFETY, list.count { it.kind == BackupKind.SAFETY })
        assertTrue(list.any { it.name == "auto-2026-02-09.json" })
        assertNull(store.read("../sleeplog.db"))
    }

    @Test
    fun deleteAllCanBeUndoneFromBackups() = runBlocking {
        val repo = repository()
        ready(repo)
        sampleHistory(30).forEach { repo.save(it) }
        val before = data(repo).entries
        repo.deleteAll()
        assertTrue(data(repo).entries.isEmpty())
        // An empty log must stay empty after a restart (no surprise auto-restore).
        val again = restart(repo)
        assertTrue(ready(again).entries.isEmpty())
        val safety = again.listBackups().first { it.name.contains("before-delete-all") }
        assertEquals(before.size, safety.count)
        assertEquals(before.size, again.restoreBackup(safety.name))
        // Restored records are marked as new again, so only their edit times differ.
        assertEquals(before, data(again).entries.map { it.copy(updatedAt = 1) })
    }

    @Test
    fun importMergeAndReplace() = runBlocking {
        val repo = repository()
        ready(repo)
        repo.save(entry(TODAY, id = "mine"))
        val file = SaveFile.encode(
            listOf(entry(TODAY.minusDays(1), id = "theirs")),
            Settings(targetBed = hm(1)),
        )
        val merged = repo.importData(SaveFile.decode(file), ImportMode.MERGE, withSettings = false)
        assertEquals(1, merged.added)
        assertEquals(2, data(repo).entries.size)
        assertEquals(hm(23), data(repo).settings.targetBed)

        repo.importData(SaveFile.decode(file), ImportMode.REPLACE, withSettings = true)
        assertEquals(listOf("theirs"), data(repo).entries.map { it.id })
        assertEquals(hm(1), data(repo).settings.targetBed)
        assertTrue(repo.listBackups().any { it.name.contains("before-import") })
    }

    @Test
    fun exportRoundTripsThousandsOfRecords() = runBlocking {
        val repo = repository()
        ready(repo)
        val history = sampleHistory(3650)
        val save = SaveFile.decode(SaveFile.encode(history, Settings(minuteStep = 1, animations = false)))
        assertEquals(history.size, save.entries.size)
        assertEquals(0, save.skipped)
        val started = System.currentTimeMillis()
        repo.importData(save, ImportMode.REPLACE, withSettings = true)
        println("import of ${history.size}: ${System.currentTimeMillis() - started}ms")
        val saved = System.currentTimeMillis()
        repo.save(entry(TODAY.plusDays(1), id = "one-more"))
        println("single save with ${history.size} records: ${System.currentTimeMillis() - saved}ms")
        val (text, count) = repo.exportJson()
        assertEquals(history.size + 1, count)
        val back = SaveFile.decode(text)
        assertEquals(data(repo).entries, back.entries)
        assertEquals(data(repo).settings, back.settings)
        assertEquals(data(repo).entries, ready(restart(repo)).entries)
    }

    @Test
    fun brokenFilesAreRefusedWithAReason() {
        val good = SaveFile.encode(listOf(entry(id = "a"), entry(TODAY.minusDays(1), id = "b")), Settings())
        val broken = listOf(
            "",
            "hello",
            good.dropLast(40),
            "{}",
            """{"format":"other","version":1,"entries":[]}""",
            """{"format":"sleeplog","version":99,"entries":[]}""",
            """{"format":"sleeplog","version":1}""",
            """{"format":"sleeplog","version":1,"entries":[{"date":"nope"}]}""",
        )
        for (text in broken) {
            try {
                SaveFile.decode(text)
                fail("accepted: $text")
            } catch (e: SaveFileException) {
                assertTrue(e.message!!.isNotBlank())
            }
        }
        assertEquals(2, SaveFile.decode("\uFEFF$good").entries.size)
    }

    @Test
    fun badRecordsInAFileAreSkippedOthersKept() {
        val save = SaveFile.decode(
            """
            {"format":"sleeplog","version":1,"entries":[
              {"date":"2026-11-29","bed":"23:00","wake":"07:00"},
              {"date":"2026-11-28","bed":"25:00","wake":"07:00"},
              {"date":"2026-11-27","bed":"23:00","wake":"07:00","rested":"abc"},
              {"date":"2026-11-26","bed":"23:00","wake":"07:00","rested":12},
              42
            ]}
            """.trimIndent(),
        )
        assertEquals(1, save.entries.size)
        assertEquals(4, save.skipped)
        assertTrue(save.entries.single().id.isNotBlank())
        // A hand-written record without id gets the same id every time.
        val text = """{"format":"sleeplog","version":1,"entries":[{"date":"2026-11-29","bed":"23:00","wake":"07:00"}]}"""
        assertEquals(SaveFile.decode(text).entries.single().id, SaveFile.decode(text).entries.single().id)
    }

    @Test
    fun csvIsEscaped() {
        val csv = SaveFile.encodeCsv(listOf(entry(note = "a, \"b\""), entry(TODAY.minusDays(1), note = "=SUM(A1)")))
        assertTrue(csv.contains("\"a, \"\"b\"\"\""))
        assertTrue(csv.contains("'=SUM(A1)"))
        assertTrue(csv.contains("2026-11-29,23:00,07:00,480,,,"))
    }

    @Test
    fun corruptedDatabaseIsQuarantinedAndRestored() = runBlocking {
        val repo = repository()
        ready(repo)
        val history = sampleHistory(60)
        repo.importData(SaveFile.decode(SaveFile.encode(history, Settings(targetBed = hm(22)))), ImportMode.REPLACE, true)
        runBlocking { repo.close() }
        open.remove(repo)

        val file = context.getDatabasePath(SaveFileName)
        file.writeBytes(ByteArray(8192) { (it * 31).toByte() })

        val again = ready(repository())
        assertNotNull(again.notice)
        assertEquals(history.size, again.entries.size)
        assertEquals(hm(22), again.settings.targetBed)
        // The damaged file is kept, not deleted.
        assertTrue(file.parentFile!!.listFiles()!!.any { it.name.contains(".corrupt-") })
    }

    @Test
    fun partlyDamagedDatabaseNeverLosesData() = runBlocking {
        val repo = repository()
        ready(repo)
        val history = sampleHistory(900)
        repo.importData(SaveFile.decode(SaveFile.encode(history, Settings())), ImportMode.REPLACE, true)
        repo.close()
        open.remove(repo)

        val file = context.getDatabasePath(SaveFileName)
        RandomAccessFile(file, "rw").use {
            // Trash a page in the middle of the file.
            val page = 4096L
            it.seek((it.length() / page / 2) * page)
            it.write(ByteArray(page.toInt()) { 0x5A })
        }

        val again = ready(repository())
        assertEquals(history.size, again.entries.size)
    }

    @Test
    fun missingDatabaseComesBackFromSnapshot() = runBlocking {
        val repo = repository()
        ready(repo)
        repo.save(entry(id = "keep"))
        repo.close()
        open.remove(repo)
        context.deleteDatabase(SleepRepository.DB_NAME)

        val again = ready(repository())
        assertEquals(listOf("keep"), again.entries.map { it.id })
        assertNotNull(again.notice)
    }

    @Test
    fun interruptedRecoveryIsFinishedOnTheNextStart() = runBlocking {
        val repo = repository()
        ready(repo)
        repo.save(entry(id = "keep"))
        repo.close()
        open.remove(repo)
        // What is left if the app dies right after the damaged file was moved away:
        // a new database with its tables but nothing in it.
        context.deleteDatabase(SleepRepository.DB_NAME)
        dev.sleeplog.data.SleepDatabase(context, SleepRepository.DB_NAME).use { it.writableDatabase }

        assertEquals(listOf("keep"), ready(repository()).entries.map { it.id })
    }

    @Test
    fun aClockSetBackDoesNotDiscardNewSnapshots() {
        val store = BackupStore(backupDir)
        val json = SaveFile.encode(listOf(entry()), Settings())
        val start = LocalDateTime.of(2026, 6, 1, 12, 0)
        repeat(20) { store.writeAuto(json, start.plusDays(it.toLong())) }
        store.writeAuto(json, LocalDateTime.of(2020, 1, 1, 0, 0))
        val names = store.list().map { it.name }
        assertTrue("auto-2020-01-01.json" in names)
        assertEquals(BackupStore.KEEP_AUTO, names.size)
    }

    @Test
    fun invalidRowsInTheDatabaseDoNotBreakLoading() = runBlocking {
        val repo = repository()
        ready(repo)
        repo.save(entry(id = "good"))
        repo.close()
        open.remove(repo)
        SQLiteDatabase.openDatabase(context.getDatabasePath(SaveFileName).path, null, SQLiteDatabase.OPEN_READWRITE).use {
            it.execSQL("INSERT INTO entries(id, date, bed, wake) VALUES('bad', 20000, 5000, 1)")
        }
        assertEquals(listOf("good"), ready(repository()).entries.map { it.id })
    }

    private companion object {
        const val SaveFileName = SleepRepository.DB_NAME
    }
}

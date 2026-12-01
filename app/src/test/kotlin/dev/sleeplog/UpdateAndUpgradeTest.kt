package dev.sleeplog

import android.app.Application
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import dev.sleeplog.core.Accent
import dev.sleeplog.data.RepoState
import dev.sleeplog.data.SleepDatabase
import dev.sleeplog.data.SleepRepository
import dev.sleeplog.net.HttpRequest
import dev.sleeplog.net.UrlTransport
import dev.sleeplog.update.UpdateManager
import dev.sleeplog.update.isNewer
import dev.sleeplog.update.versionParts
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.io.IOException

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class UpdateAndUpgradeTest {
    private val context: Application = ApplicationProvider.getApplicationContext()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val clock = TestClock()
    private val github = CannedTransport(body = releaseJson("v1.2.0"))

    @After
    fun close() = scope.cancel()

    private fun prefs() = context.getSharedPreferences("updates-test", Context.MODE_PRIVATE)

    private fun manager(current: String = "1.1.0") =
        UpdateManager(github, prefs(), scope, clock, Dispatchers.IO, current)

    private fun UpdateManager.checkAndWait(manual: Boolean = true) = runBlocking {
        check(manual)
        withTimeout(10_000) { status.first { !it.checking } }
    }

    @Test
    fun versionsCompareByNumbers() {
        assertTrue(isNewer("v1.10.0", "1.9.3"))
        assertTrue(isNewer("2", "1.99"))
        assertTrue(isNewer("1.1.1", "1.1"))
        assertFalse(isNewer("v1.1.0", "1.1"))
        assertFalse(isNewer("1.0.0", "1.1.0"))
        assertFalse(isNewer("latest", "1.1.0"))
        assertEquals(listOf(1, 2, 3), versionParts("v1.2.3-beta"))
        assertNull(versionParts("release"))
    }

    @Test
    fun aNewerReleaseIsAnnouncedAndRemembered() {
        val updates = manager()
        val status = updates.checkAndWait()
        assertEquals("1.2.0", status.notice!!.version)
        assertTrue(status.notice!!.downloadUrl.endsWith("/v1.2.0/sleeplog.apk"))
        assertTrue(status.message!!.contains("1.2.0"))
        // Still known after a restart without a connection.
        github.offline = true
        assertEquals("1.2.0", manager().status.value.notice!!.version)
        // And forgotten once that version is installed.
        assertNull(manager(current = "1.2.0").status.value.available)
    }

    @Test
    fun skippedVersionStaysQuietUntilAskedOrSuperseded() {
        val updates = manager()
        updates.checkAndWait()
        updates.hide()
        assertNull(updates.status.value.notice)
        assertNotNull(updates.status.value.available)
        assertNull(updates.checkAndWait(manual = false).notice)
        github.body = releaseJson("v1.3.0")
        assertEquals("1.3.0", updates.checkAndWait(manual = false).notice!!.version)
    }

    @Test
    fun checksAtStartAreRareAndCanBeSwitchedOff() {
        prefs().edit().clear().apply()
        val updates = manager()
        updates.onForeground()
        runBlocking { withTimeout(10_000) { updates.status.first { it.checkedAt != null && !it.checking } } }
        updates.onForeground()
        updates.onForeground()
        assertEquals(1, github.calls)
        clock.advance(7 * 3600)
        updates.setAuto(false)
        updates.onForeground()
        assertEquals(1, github.calls)
    }

    @Test
    fun problemsAreQuietUnlessTheUserAsked() {
        prefs().edit().clear().apply()
        github.offline = true
        val updates = manager()
        assertNull(updates.checkAndWait(manual = false).message)
        assertTrue(updates.checkAndWait().message!!.contains("нет связи"))
        github.offline = false
        github.code = 403
        assertTrue(updates.checkAndWait().message!!.contains("ограничил"))
        github.code = 404
        assertTrue(updates.checkAndWait().message!!.contains("последняя"))
        github.code = 200
        github.body = "<html>"
        assertNotNull(updates.checkAndWait().message)
        assertNull(updates.status.value.available)
    }

    @Test
    fun onlyLinksToThisProjectAreAccepted() {
        prefs().edit().clear().apply()
        github.body = releaseJson("v9.0.0", apk = "https://evil.example/sleeplog.apk")
        val release = manager().checkAndWait().notice!!
        assertEquals(release.pageUrl, release.downloadUrl)
        assertTrue(release.downloadUrl.startsWith("https://github.com/Camokas/SleepLog/"))
    }

    @Test
    fun transportSendsAndReadsEverything() {
        val seen = ArrayList<FakeRequest>()
        MiniServer { request ->
            seen.add(request)
            when (request.path) {
                "/error" -> FakeResponse(409, """{"x":1}""")
                "/same" -> FakeResponse(304)
                "/moved" -> FakeResponse(302, ByteArray(0), mapOf("Location" to "/echo"))
                else -> FakeResponse(200, request.body, mapOf("X-Answer" to "yes"))
            }
        }.use { server ->
            val transport = UrlTransport(5_000, 5_000, maxBytes = 1_000_000)
            val bytes = ByteArray(300_000) { it.toByte() }
            val echo = transport.execute(HttpRequest("POST", "${server.url}/echo", mapOf("Content-Type" to "application/octet-stream"), bytes))
            assertArrayEquals(bytes, echo.body)
            assertEquals("yes", echo.header("x-answer"))
            val error = transport.execute(HttpRequest("GET", "${server.url}/error"))
            assertEquals(409, error.code)
            assertEquals("""{"x":1}""", error.text)
            assertEquals(304, transport.execute(HttpRequest("GET", "${server.url}/same", mapOf("If-None-Match" to "e"))).code)
            assertEquals("e", seen.last().headers["if-none-match"])
            // A signed request is never redirected: the token must not wander.
            val signed = transport.execute(HttpRequest("GET", "${server.url}/moved", mapOf("Authorization" to "Bearer t")))
            assertEquals(302, signed.code)
            try {
                UrlTransport(5_000, 5_000, maxBytes = 10).execute(HttpRequest("POST", "${server.url}/echo", body = bytes))
                fail("must refuse oversized answers")
            } catch (e: IOException) {
                // expected
            }
        }
    }

    // region upgrade from 1.0.0

    /** Exactly the schema version 1.0.0 created. */
    private fun createVersion1(name: String) {
        context.deleteDatabase(name)
        val file = context.getDatabasePath(name).also { it.parentFile!!.mkdirs() }
        SQLiteDatabase.openOrCreateDatabase(file, null).use { db ->
            db.execSQL(
                "CREATE TABLE entries(id TEXT PRIMARY KEY NOT NULL, date INTEGER NOT NULL, bed INTEGER NOT NULL, " +
                    "wake INTEGER NOT NULL, rested INTEGER, sleepy INTEGER, note TEXT NOT NULL DEFAULT '', " +
                    "created INTEGER NOT NULL DEFAULT 0, updated INTEGER NOT NULL DEFAULT 0)",
            )
            db.execSQL("CREATE INDEX entries_date ON entries(date)")
            db.execSQL("CREATE TABLE meta(key TEXT PRIMARY KEY NOT NULL, value TEXT NOT NULL)")
            for (e in sampleHistory(400)) {
                db.execSQL(
                    "INSERT INTO entries VALUES(?, ?, ?, ?, ?, ?, ?, ?, ?)",
                    arrayOf<Any?>(e.id, e.date.toEpochDay(), e.bed, e.wake, e.rested, e.sleepy, e.note, e.createdAt, e.updatedAt),
                )
            }
            for ((k, v) in listOf("initialized" to "1", "targetBed" to "30", "targetWake" to "510", "accent" to "amber")) {
                db.execSQL("INSERT INTO meta VALUES(?, ?)", arrayOf(k, v))
            }
            db.version = 1
        }
    }

    @Test
    fun aVersion1DatabaseUpgradesWithoutLosingAnything() = runBlocking {
        val name = "upgrade.db"
        createVersion1(name)
        val repo = SleepRepository(context, scope, clock = clock, dbName = name, backupDir = File(context.filesDir, "up"))
        repo.load()
        val state = withTimeout(15_000) { repo.state.first { it !is RepoState.Loading } }
        val data = (state as RepoState.Ready).data
        assertEquals(sampleHistory(400).sortedWith(dev.sleeplog.core.ENTRY_ORDER), data.entries)
        assertEquals(30, data.settings.targetBed)
        assertEquals(Accent.AMBER, data.settings.accent)
        assertNull(data.notice)
        assertTrue(data.deleted.isEmpty())
        // The goal chosen in 1.0.0 counts as newer than an untouched default elsewhere.
        assertEquals(1L, data.goalUpdatedAt)

        repo.delete(data.entries.first().id)
        assertEquals(1, (repo.state.value as RepoState.Ready).data.deleted.size)
        repo.close()
        SQLiteDatabase.openDatabase(context.getDatabasePath(name).path, null, SQLiteDatabase.OPEN_READONLY).use {
            assertEquals(SleepDatabase.SCHEMA_VERSION, it.version)
        }
    }

    @Test
    fun aSaveFileFromVersion1StillImports() {
        val old = """
            {
            "format": "sleeplog",
            "version": 1,
            "exportedAt": "2026-11-30T09:00:00",
            "settings": {"targetBed":"23:00","targetWake":"07:00","accent":"green","haptics":true,"animations":true,"minuteStep":5},
            "count": 1,
            "entries": [
            {"id":"a1","date":"2026-11-29","bed":"23:40","wake":"07:15","rested":7,"sleepy":null,"note":"","created":1,"updated":2}
            ]
            }
        """.trimIndent()
        val save = dev.sleeplog.data.SaveFile.decode(old)
        assertEquals(1, save.entries.size)
        assertTrue(save.deleted.isEmpty())
        assertEquals(0L, save.goalUpdatedAt)
    }

    // endregion
}

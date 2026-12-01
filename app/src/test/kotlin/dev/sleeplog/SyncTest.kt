package dev.sleeplog

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import dev.sleeplog.core.Settings
import dev.sleeplog.data.ImportMode
import dev.sleeplog.data.RepoState
import dev.sleeplog.data.SaveFile
import dev.sleeplog.data.SleepRepository
import dev.sleeplog.data.SyncChoice
import dev.sleeplog.net.HttpTransport
import dev.sleeplog.sync.DropboxClient
import dev.sleeplog.sync.SyncEngine
import dev.sleeplog.sync.SyncException
import dev.sleeplog.sync.SyncManager
import dev.sleeplog.sync.SyncOutcome
import dev.sleeplog.sync.SyncProblem
import dev.sleeplog.sync.SyncResolution
import dev.sleeplog.sync.SyncStatus
import dev.sleeplog.sync.TokenVault
import dev.sleeplog.sync.contentHash
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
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
import kotlin.random.Random

/** Synchronisation between several "phones" through a fake Dropbox over real HTTP. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class SyncTest {
    private val context: Application = ApplicationProvider.getApplicationContext()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val clock = TestClock()
    private val cloud = FakeDropbox()
    private val phones = ArrayList<Phone>()

    private inner class Phone(
        name: String,
        vault: TokenVault = cloud.signedInVault(),
        transport: HttpTransport = cloud.transport,
    ) {
        val repo = SleepRepository(
            context, scope, clock = clock,
            dbName = "$name.db", backupDir = File(context.filesDir, "backups-$name"),
        )
        val client = DropboxClient(transport, vault, clock, cloud.endpoints, pause = {})
        val engine = SyncEngine(repo, client, clock, Dispatchers.IO)
        val entries get() = (repo.state.value as RepoState.Ready).data.entries
        val settings get() = (repo.state.value as RepoState.Ready).data.settings
        val ids get() = entries.map { it.id }.toSet()

        init {
            context.deleteDatabase("$name.db")
            File(context.filesDir, "backups-$name").deleteRecursively()
            runBlocking {
                repo.load()
                withTimeout(15_000) { repo.state.first { it !is RepoState.Loading } }
            }
            phones.add(this)
        }

        fun sync(resolution: SyncResolution? = null): SyncOutcome = runBlocking {
            clock.advance(10)
            engine.sync(resolution)
        }

        fun save(back: Long, id: String, rested: Int? = null) = runBlocking {
            clock.advance(1)
            repo.save(entry(TODAY.minusDays(back), id = id, rested = rested, updatedAt = clock.millis()))
        }

        fun remove(id: String) = runBlocking {
            clock.advance(1)
            repo.delete(id)
        }

        fun fill(count: Int) = runBlocking {
            clock.advance(1)
            val history = (0 until count).map { entry(TODAY.minusDays(it.toLong()), id = "n$it", updatedAt = clock.millis()) }
            repo.importData(dev.sleeplog.data.ParsedSave(history, null, 0, null), ImportMode.MERGE, false)
        }
    }

    @After
    fun close() {
        runBlocking { phones.forEach { it.repo.close() } }
        scope.cancel()
        cloud.close()
    }

    private fun cloudSave() = SaveFile.decode(String(cloud.file!!))

    private fun failsWith(problem: SyncProblem, block: () -> Unit): String {
        try {
            block()
        } catch (e: SyncException) {
            assertEquals(e.message, problem, e.problem)
            return e.message!!
        }
        fail("expected $problem")
        return ""
    }

    @Test
    fun recordsTravelBetweenPhones() {
        val one = Phone("one")
        one.save(1, "a", rested = 5)
        assertTrue((one.sync() as SyncOutcome.Done).uploaded)
        assertEquals(1, cloudSave().entries.size)

        val two = Phone("two")
        two.save(2, "b")
        val pulled = two.sync() as SyncOutcome.Done
        assertEquals(1, pulled.local.added)
        assertEquals(setOf("a", "b"), two.ids)
        one.sync()
        assertEquals(setOf("a", "b"), one.ids)
        assertEquals(one.entries, two.entries)
    }

    @Test
    fun editsAndDeletionsTravel() {
        val one = Phone("one")
        one.save(1, "a", rested = 5)
        one.save(2, "b")
        one.sync()
        val two = Phone("two")
        two.sync()

        two.save(1, "a", rested = 9)
        two.remove("b")
        two.sync()
        one.sync()
        assertEquals(setOf("a"), one.ids)
        assertEquals(9, one.entries.single().rested)

        // Undo on one phone brings the record back on both.
        one.save(2, "b")
        one.sync()
        two.sync()
        assertEquals(setOf("a", "b"), two.ids)
    }

    @Test
    fun laterEditWinsAfterBothPhonesChangedARecord() {
        val one = Phone("one")
        val two = Phone("two")
        one.save(1, "a", rested = 1)
        one.sync()
        two.sync()
        one.save(1, "a", rested = 2)
        two.save(1, "a", rested = 3)
        one.sync()
        two.sync()
        one.sync()
        assertEquals(3, one.entries.single().rested)
        assertEquals(3, two.entries.single().rested)
    }

    @Test
    fun nothingNewMeansNoTransfer() {
        val one = Phone("one")
        one.save(1, "a")
        one.sync()
        // The first check after an upload reads the file once to learn its ETag...
        assertEquals(SyncOutcome.UpToDate, one.sync())
        val uploads = cloud.count("/2/files/upload")
        assertEquals(SyncOutcome.UpToDate, one.sync())
        // ...and from then on Dropbox only answers "not modified".
        val last = cloud.requests.last { it.path == "/2/files/download" }
        assertNotNull(last.headers["if-none-match"])
        assertEquals(uploads, cloud.count("/2/files/upload"))
    }

    @Test
    fun concurrentWriteIsDetectedAndNothingIsLost() {
        val one = Phone("one")
        one.save(1, "a")
        one.sync()
        val two = Phone("two")
        two.sync()

        two.save(2, "b")
        one.save(3, "c")
        // Phone two uploads between phone one's read and write.
        cloud.beforeUpload = {
            val save = cloudSave()
            val theirs = save.entries + entry(TODAY.minusDays(2), id = "b", updatedAt = clock.millis())
            cloud.put(SaveFile.encode(theirs, Settings()).toByteArray())
        }
        one.sync()
        assertEquals(setOf("a", "b", "c"), one.ids)
        assertEquals(setOf("a", "b", "c"), cloudSave().entries.map { it.id }.toSet())
    }

    @Test
    fun wipingOnePhoneAsksBeforeTouchingTheCloud() {
        val one = Phone("one")
        one.fill(20)
        one.sync()
        runBlocking { one.repo.deleteAll() }
        val before = cloud.file!!.copyOf()
        val question = one.sync() as SyncOutcome.NeedsConfirmation
        assertEquals(20, question.cloud.removed)
        assertTrue(before.contentEquals(cloud.file!!))
        assertTrue(one.entries.isEmpty())

        // "Dropbox is right": everything returns.
        one.sync(SyncResolution(question.rev, SyncChoice.CLOUD))
        assertEquals(20, one.entries.size)
        assertEquals(SyncOutcome.UpToDate, one.sync())
    }

    @Test
    fun confirmedWipeReachesTheCloudAndTheOtherPhoneIsAskedToo() {
        val one = Phone("one")
        one.fill(20)
        one.sync()
        val two = Phone("two")
        two.sync()
        runBlocking { one.repo.deleteAll() }
        val question = one.sync() as SyncOutcome.NeedsConfirmation
        one.sync(SyncResolution(question.rev, SyncChoice.PHONE))
        assertTrue(cloudSave().entries.isEmpty())

        val other = two.sync() as SyncOutcome.NeedsConfirmation
        assertEquals(20, other.local.removed)
        assertEquals(20, two.entries.size)
        // The second phone keeps its records and puts them back.
        two.sync(SyncResolution(other.rev, SyncChoice.PHONE))
        assertEquals(20, two.entries.size)
        assertEquals(20, cloudSave().entries.size)
        one.sync()
        assertEquals(20, one.entries.size)
    }

    @Test
    fun acceptingALargeChangeKeepsASnapshot() {
        val one = Phone("one")
        one.fill(10)
        one.sync()
        val two = Phone("two")
        two.sync()
        runBlocking { one.repo.deleteAll() }
        val first = one.sync() as SyncOutcome.NeedsConfirmation
        one.sync(SyncResolution(first.rev, SyncChoice.MERGE))
        val question = two.sync() as SyncOutcome.NeedsConfirmation
        two.sync(SyncResolution(question.rev, SyncChoice.MERGE))
        assertTrue(two.entries.isEmpty())
        val backup = runBlocking { two.repo.listBackups() }.first { it.name.contains("before-sync") }
        assertEquals(10, backup.count)
        // Restoring it is stronger than the earlier deletion, here and in the cloud.
        runBlocking { two.repo.restoreBackup(backup.name) }
        two.sync()
        assertEquals(10, two.entries.size)
        assertEquals(10, cloudSave().entries.size)
    }

    @Test
    fun anAnswerDoesNotApplyToACloudThatChangedSince() {
        val one = Phone("one")
        one.fill(10)
        one.sync()
        runBlocking { one.repo.deleteAll() }
        val question = one.sync() as SyncOutcome.NeedsConfirmation
        cloud.put(cloud.file!!)
        assertTrue(one.sync(SyncResolution(question.rev, SyncChoice.PHONE)) is SyncOutcome.NeedsConfirmation)
        assertEquals(10, cloudSave().entries.size)
    }

    @Test
    fun replacingTheLogFromAFileIsNotUndoneByTheCloud() {
        val one = Phone("one")
        one.save(1, "a", rested = 5)
        one.save(2, "b")
        one.sync()
        val file = SaveFile.encode(listOf(entry(TODAY.minusDays(1), id = "a", rested = 1, updatedAt = 1)), Settings())
        runBlocking {
            clock.advance(5)
            one.repo.importData(SaveFile.decode(file), ImportMode.REPLACE, false)
        }
        one.sync()
        assertEquals(setOf("a"), one.ids)
        assertEquals(1, one.entries.single().rested)
        assertEquals(1, cloudSave().entries.single().rested)
    }

    @Test
    fun mergeImportBringsDeletedRecordsBackForGood() {
        val one = Phone("one")
        one.save(1, "a")
        val export = runBlocking { one.repo.exportJson().first }
        one.sync()
        one.remove("a")
        one.sync()
        runBlocking {
            clock.advance(5)
            one.repo.importData(SaveFile.decode(export), ImportMode.MERGE, false)
        }
        one.sync()
        assertEquals(setOf("a"), one.ids)
        assertEquals(1, cloudSave().entries.size)
    }

    @Test
    fun sleepGoalTravelsButAppearanceStays() {
        val one = Phone("one")
        runBlocking { one.repo.updateSettings { it.copy(targetBed = hm(0, 30), accent = dev.sleeplog.core.Accent.AMBER) } }
        one.sync()
        val two = Phone("two")
        two.sync()
        assertEquals(hm(0, 30), two.settings.targetBed)
        assertEquals(dev.sleeplog.core.Accent.GREEN, two.settings.accent)
        clock.advance(100)
        runBlocking { two.repo.updateSettings { it.copy(targetWake = hm(9)) } }
        two.sync()
        one.sync()
        assertEquals(hm(9), one.settings.targetWake)
        assertEquals(dev.sleeplog.core.Accent.AMBER, one.settings.accent)
    }

    @Test
    fun aSlowClockDoesNotMakeEditsDisappear() {
        val one = Phone("one")
        one.save(1, "a", rested = 5)
        one.sync()
        // The clock jumps a year back, then the record is edited.
        clock.advance(-365L * 24 * 3600)
        runBlocking { one.repo.save(one.entries.single().copy(rested = 7, updatedAt = clock.millis())) }
        one.sync()
        assertEquals(7, one.entries.single().rested)
        assertEquals(7, cloudSave().entries.single().rested)
    }

    @Test
    fun unreadableCloudFileIsNeverOverwrittenSilently() {
        val one = Phone("one")
        one.save(1, "a")
        for (broken in listOf(
            "garbage",
            """{"format":"sleeplog","version":99,"entries":[]}""",
            """{"format":"sleeplog","version":1,"entries":[{"date":"2026-11-29","bed":"23:00","wake":"07:00"},{"date":"x"}]}""",
        )) {
            cloud.put(broken.toByteArray())
            failsWith(SyncProblem.CLOUD_UNREADABLE) { one.sync() }
            assertEquals(broken, String(cloud.file!!))
            assertEquals(setOf("a"), one.ids)
        }
        runBlocking { one.engine.overwriteCloud() }
        assertEquals(1, cloudSave().entries.size)
        assertEquals(SyncOutcome.UpToDate, one.sync())
    }

    @Test
    fun aDeletedCloudFileIsSimplyRecreated() {
        val one = Phone("one")
        one.save(1, "a")
        one.sync()
        cloud.file = null
        one.sync()
        // Nothing changed locally, so the ETag check came back "not found" and re-uploads.
        assertEquals(1, cloudSave().entries.size)
        assertEquals(setOf("a"), one.ids)
    }

    @Test
    fun expiredAccessIsRenewedQuietly() {
        val one = Phone("one")
        one.save(1, "a")
        one.sync()
        cloud.expireAccessTokens()
        one.save(2, "b")
        one.sync()
        assertEquals(2, cloudSave().entries.size)
        // Also renewed by the clock, before Dropbox has to refuse it.
        val refreshes = cloud.count("/oauth2/token")
        clock.advance(5 * 3600)
        one.sync()
        assertEquals(refreshes + 1, cloud.count("/oauth2/token"))
    }

    @Test
    fun revokedAccessAsksToConnectAgain() {
        val one = Phone("one")
        one.save(1, "a")
        one.sync()
        cloud.refreshValid = false
        cloud.expireAccessTokens()
        failsWith(SyncProblem.REAUTH) { one.sync() }
        assertEquals(setOf("a"), one.ids)
    }

    @Test
    fun passingTroubleIsRetried() {
        val one = Phone("one")
        one.sync()
        one.save(1, "a")
        cloud.failures.add(FakeResponse(500, "{}"))
        cloud.failures.add(FakeResponse(429, ByteArray(0), mapOf("Retry-After" to "1")))
        one.sync()
        assertEquals(1, cloudSave().entries.size)
    }

    @Test
    fun lastingTroubleIsReportedAndHarmless() {
        val one = Phone("one")
        one.save(1, "a")
        one.sync()
        val before = cloud.file!!.copyOf()
        one.save(2, "b")
        repeat(3) { cloud.failures.add(FakeResponse(503, "{}")) }
        failsWith(SyncProblem.OFFLINE) { one.sync() }
        cloud.failures.add(FakeResponse(409, """{"error_summary":"path/insufficient_space/..","error":{}}"""))
        assertTrue(failsWith(SyncProblem.OTHER) { one.sync() }.contains("место"))
        cloud.failures.add(FakeResponse(401, """{"error_summary":"missing_scope/..","error":{".tag":"missing_scope","required_scope":"files.content.read"}}"""))
        assertTrue(failsWith(SyncProblem.REAUTH) { one.sync() }.contains("files.content.read"))
        assertTrue(before.contentEquals(cloud.file!!))
        assertEquals(setOf("a", "b"), one.ids)
        one.sync()
        assertEquals(2, cloudSave().entries.size)
    }

    @Test
    fun noConnectionChangesNothing() {
        val one = Phone("one", transport = OfflineTransport)
        one.save(1, "a")
        failsWith(SyncProblem.OFFLINE) { one.sync() }
        assertEquals(setOf("a"), one.ids)
        assertNull(runBlocking { one.repo.syncMark() }.rev)
    }

    @Test
    fun aLostUploadAnswerDoesNotDuplicateOrLose() {
        var drop = false
        val flaky = HttpTransport { request ->
            val response = cloud.transport.execute(request)
            if (drop && request.url.endsWith("/upload")) {
                drop = false
                throw IOException("connection reset after the server stored the file")
            }
            response
        }
        val one = Phone("one", transport = flaky)
        one.save(1, "a")
        drop = true
        one.sync()
        assertEquals(1, cloudSave().entries.size)
        assertEquals(1, one.entries.size)
        one.save(2, "b")
        drop = true
        one.sync()
        assertEquals(2, cloudSave().entries.size)
    }

    @Test
    fun randomUseOnTwoPhonesConverges() {
        val one = Phone("one")
        val two = Phone("two")
        val random = Random(42)
        fun settle(phone: Phone) {
            val outcome = phone.sync()
            if (outcome is SyncOutcome.NeedsConfirmation) {
                phone.sync(SyncResolution(outcome.rev, SyncChoice.MERGE))
            }
        }
        repeat(120) {
            val phone = if (random.nextBoolean()) one else two
            when (random.nextInt(10)) {
                in 0..4 -> {
                    val n = random.nextInt(12)
                    phone.save(n.toLong(), "r$n", rested = random.nextInt(11))
                }
                5, 6 -> phone.entries.randomOrNull(random)?.let { phone.remove(it.id) }
                else -> settle(phone)
            }
        }
        settle(one)
        settle(two)
        settle(one)
        assertEquals(one.entries, two.entries)
        assertEquals(one.entries.map { it.id }, cloudSave().entries.map { it.id })
    }

    @Test
    fun tenYearsSyncInOneGo() {
        val one = Phone("one")
        runBlocking {
            one.repo.importData(dev.sleeplog.data.ParsedSave(sampleHistory(3650), null, 0, null), ImportMode.MERGE, false)
        }
        val started = System.currentTimeMillis()
        one.sync()
        val two = Phone("two")
        two.sync()
        println("sync of ${one.entries.size} records, ${cloud.file!!.size / 1024} KB: ${System.currentTimeMillis() - started}ms")
        assertEquals(one.entries, two.entries)
    }

    @Test
    fun contentHashFollowsDropbox() {
        // Empty input: SHA-256 of nothing. One block: SHA-256 of the block's SHA-256.
        assertEquals("e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855", contentHash(ByteArray(0)))
        val sha = java.security.MessageDigest.getInstance("SHA-256")
        val first = sha.digest(ByteArray(4 * 1024 * 1024))
        val second = sha.digest(ByteArray(1))
        val expected = sha.digest(first + second).joinToString("") { "%02x".format(it) }
        assertEquals(expected, contentHash(ByteArray(4 * 1024 * 1024 + 1)))
    }

    // region sign in and triggers

    private fun manager(phone: Phone, name: String): SyncManager {
        val prefs = context.getSharedPreferences(name, Context.MODE_PRIVATE)
        prefs.edit().clear().apply()
        return SyncManager(phone.repo, phone.client, prefs, scope, clock, Dispatchers.IO, debounceMillis = 150)
    }

    private fun SyncManager.await(condition: (SyncStatus) -> Boolean): SyncStatus =
        runBlocking { withTimeout(15_000) { status.first(condition) } }

    private fun until(condition: () -> Boolean) = runBlocking {
        withTimeout(15_000) { while (!condition()) delay(20) }
    }

    @Test
    fun signInWithACodeThenSyncThenDisconnect() {
        val vault = MemoryVault()
        val phone = Phone("one", vault = vault)
        phone.save(1, "a")
        val sync = manager(phone, "p1")
        assertEquals(false, sync.await { it.known }.linked)

        val url = runBlocking { sync.startSignIn("testappkey12345") }!!
        assertTrue(url.startsWith("https://www.dropbox.com/oauth2/authorize?client_id=testappkey12345"))
        assertTrue("token_access_type=offline" in url && "code_challenge_method=S256" in url)
        assertTrue("redirect_uri" !in url && "secret" !in url)
        cloud.challenge = url.substringAfter("code_challenge=").substringBefore('&')

        // The app is killed while the user is in the browser: a new manager carries on.
        val again = manager(phone, "p1")
        assertTrue(again.await { it.known }.signingIn)
        assertEquals(false, runBlocking { again.finishSignIn("wrong") })
        assertTrue(again.status.value.message!!.contains("код"))
        assertTrue(runBlocking { again.finishSignIn("  good-code \n") })
        again.await { it.linked && it.lastSyncAt != null }
        until { cloud.file != null }
        assertTrue("refresh-1" in vault.read()!!)

        again.disconnect()
        again.await { !it.linked }
        assertNull(vault.read())
        assertEquals(false, cloud.refreshValid)
        assertEquals(setOf("a"), phone.ids)
    }

    @Test
    fun badKeyAndMissingPermissionsAreExplained() {
        val phone = Phone("one", vault = MemoryVault())
        val sync = manager(phone, "p2")
        assertNull(runBlocking { sync.startSignIn("bad key!") })
        assertNotNull(sync.status.value.message)
        val url = runBlocking { sync.startSignIn("testappkey12345") }!!
        cloud.challenge = url.substringAfter("code_challenge=").substringBefore('&')
        cloud.grantedScope = "files.metadata.read"
        assertEquals(false, runBlocking { sync.finishSignIn("good-code") })
        assertTrue(sync.status.value.message!!.contains("files.content.write"))
        assertEquals(false, sync.status.value.linked)
    }

    @Test
    fun changesSyncAfterAPauseAndWhenLeavingTheApp() {
        val phone = Phone("one")
        val sync = manager(phone, "p3")
        sync.await { it.known && it.linked }

        sync.onForeground()
        until { cloud.file != null }
        val uploads = cloud.count("/2/files/upload")

        // Several quick changes become one upload.
        repeat(5) {
            phone.save(it.toLong(), "q$it")
            sync.onLocalChange()
        }
        until { cloud.file != null && cloudSave().entries.size == 5 }
        assertEquals(uploads + 1, cloud.count("/2/files/upload"))

        // Leaving the app does not wait for the pause to end.
        phone.save(9, "late")
        sync.onLocalChange()
        sync.onBackground()
        until { cloudSave().entries.size == 6 }

        // Switched off: nothing happens on its own.
        sync.setAuto(false)
        sync.await { !it.busy }
        phone.save(10, "manual")
        sync.onLocalChange()
        clock.advance(100)
        sync.onForeground()
        runBlocking { delay(600) }
        assertEquals(6, cloudSave().entries.size)
        sync.request()
        until { cloudSave().entries.size == 7 }
    }

    @Test
    fun theManagerAsksAndCarriesOutTheAnswer() {
        val phone = Phone("one")
        phone.fill(12)
        phone.sync()
        runBlocking { phone.repo.deleteAll() }
        val sync = manager(phone, "p4")
        sync.await { it.linked }
        sync.request()
        val asked = sync.await { it.question != null && !it.busy }
        assertTrue(asked.needsAttention)
        sync.answer(SyncChoice.CLOUD)
        until { phone.entries.size == 12 }
        assertNull(sync.await { !it.busy }.question)
    }

    @Test
    fun managerReportsOfflineWithoutNagging() {
        val phone = Phone("one", transport = OfflineTransport)
        val sync = manager(phone, "p5")
        sync.await { it.linked }
        sync.request()
        val status = sync.await { it.problem != null && !it.busy }
        assertEquals(SyncProblem.OFFLINE, status.problem)
        assertEquals(false, status.needsAttention)
    }

    // endregion
}

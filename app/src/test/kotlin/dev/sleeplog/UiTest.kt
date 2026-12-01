@file:OptIn(com.github.takahirom.roborazzi.ExperimentalRoborazziApi::class)

package dev.sleeplog

import android.app.Application
import android.net.Uri
import androidx.activity.ComponentActivity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.test.swipeLeft
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.captureRoboImage
import com.github.takahirom.roborazzi.captureScreenRoboImage
import dev.sleeplog.core.Accent
import dev.sleeplog.core.SleepEntry
import dev.sleeplog.data.ImportMode
import dev.sleeplog.data.RepoState
import dev.sleeplog.data.SaveFile
import dev.sleeplog.data.SleepRepository
import dev.sleeplog.sync.DropboxClient
import dev.sleeplog.sync.DropboxEndpoints
import dev.sleeplog.sync.Encryption
import dev.sleeplog.sync.EncryptionStore
import dev.sleeplog.sync.SyncCrypto
import dev.sleeplog.sync.SyncManager
import dev.sleeplog.update.UpdateManager
import dev.sleeplog.ui.AppRoot
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset

/** Drives the real UI on the JVM and saves screenshots to build/screenshots. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w393dp-h851dp-xxhdpi")
class UiTest {
    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    private val context: Application = ApplicationProvider.getApplicationContext()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val clock = Clock.fixed(Instant.parse("2026-11-29T18:00:00Z"), ZoneOffset.UTC)
    private lateinit var repo: SleepRepository
    private lateinit var vm: SleepViewModel

    private fun launch(
        history: List<SleepEntry> = sampleHistory(120),
        animations: Boolean = false,
        accent: Accent = Accent.GREEN,
    ) {
        context.deleteDatabase(SleepRepository.DB_NAME)
        File(context.filesDir, "backups").deleteRecursively()
        repo = SleepRepository(context, scope, clock = clock)
        runBlocking {
            repo.load()
            repo.state.first { it is RepoState.Ready }
            repo.updateSettings { it.copy(animations = animations, accent = accent) }
            if (history.isNotEmpty()) {
                repo.importData(dev.sleeplog.data.ParsedSave(history, null, 0, null), ImportMode.REPLACE, false)
            }
        }
        vm = viewModel()
        recordToasts()
        rule.setContent { AppRoot(vm) }
        waitFor("tab:home")
        rule.waitUntil(15_000) { (vm.ui.value as? UiState.Ready)?.state?.data?.entries?.size == history.size }
        rule.waitForIdle()
    }

    /** Replaced by tests that need a Dropbox or a GitHub to talk to. */
    private var dropbox: FakeDropbox? = null
    private var vault: MemoryVault = MemoryVault()
    private val github = CannedTransport(code = 404)

    private fun viewModel(): SleepViewModel {
        for (name in listOf("sync-ui", "updates-ui")) {
            context.getSharedPreferences(name, android.content.Context.MODE_PRIVATE).edit().clear().apply()
        }
        val fake = dropbox
        val client = DropboxClient(
            fake?.transport ?: OfflineTransport,
            vault,
            clock,
            fake?.endpoints ?: DropboxEndpoints(),
            pause = {},
        )
        val syncPrefs = context.getSharedPreferences("sync-ui", android.content.Context.MODE_PRIVATE)
        sync = SyncManager(
            repo, client, EncryptionStore(syncPrefs, MemoryVault()), syncPrefs,
            scope, clock, Dispatchers.IO, debounceMillis = 100, iterations = 100_000,
        )
        val updates = UpdateManager(
            github,
            context.getSharedPreferences("updates-ui", android.content.Context.MODE_PRIVATE),
            scope, clock, Dispatchers.IO, current = "1.1.0",
        )
        return SleepViewModel(context, repo, clock, Dispatchers.Default, Dispatchers.IO, sync, updates)
    }

    private lateinit var sync: SyncManager

    @After
    fun tearDown() {
        dropbox?.close()
        runBlocking { repo.close() }
        scope.cancel()
    }

    private val entries get() = (repo.state.value as RepoState.Ready).data.entries

    /** The test thread is the main thread: dialogs and posted work need it to be idled. */
    private fun idleMain() = org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()

    /** A message at the bottom of the screen covers the lowest buttons until it goes away. */
    private fun dismissToast() {
        idleMain()
        rule.runOnIdle { vm.toast.value?.let { vm.toastShown(it.id) } }
        waitGone("toast")
    }

    /** Scrolls to a button of the settings screen and taps it. */
    private fun tapSetting(node: androidx.compose.ui.test.SemanticsNodeInteraction) {
        dismissToast()
        node.performScrollTo().performClick()
        rule.waitForIdle()
        idleMain()
        rule.waitForIdle()
    }

    private fun waitFor(tag: String) {
        rule.waitUntil(15_000) {
            idleMain()
            rule.onAllNodesWithTag(tag, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        }
    }

    private fun waitGone(tag: String) {
        rule.waitUntil(15_000) { rule.onAllNodesWithTag(tag, useUnmergedTree = true).fetchSemanticsNodes().isEmpty() }
    }

    private fun waitData(condition: () -> Boolean) {
        try {
            rule.waitUntil(15_000) {
                // The test thread is the main thread: run what background work posted back to it.
                org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
                condition()
            }
        } catch (e: androidx.compose.ui.test.ComposeTimeoutException) {
            throw AssertionError(
                "timeout: entries=${entries.size} busy=${vm.busy.value} toasts=$toasts preview=${vm.importPreview.value != null}",
                e,
            )
        }
        rule.waitForIdle()
    }

    /** Toasts disappear by themselves (and the test clock is fast), so keep a history. */
    private val toasts = java.util.Collections.synchronizedList(ArrayList<Toast>())

    private fun recordToasts() {
        scope.launch(Dispatchers.Unconfined) { vm.toast.filterNotNull().collect { toasts.add(it) } }
    }

    private fun shot(name: String) {
        rule.waitForIdle()
        rule.onRoot().captureRoboImage("build/screenshots/$name.png")
    }

    private fun screenShot(name: String) {
        rule.waitForIdle()
        captureScreenRoboImage("build/screenshots/$name.png")
    }

    private fun tab(name: String) {
        rule.onNodeWithTag("tab:$name").performClick()
        rule.waitForIdle()
    }

    private fun setRating(name: String, value: Int) {
        rule.onNodeWithTag("rating:$name").performScrollTo()
        rule.onNodeWithTag("rating:$name").performTouchInput {
            click(androidx.compose.ui.geometry.Offset(width * (value + 0.5f) / 11f, centerY))
        }
        rule.waitForIdle()
    }

    private fun isVisible(text: String, substring: Boolean): Boolean {
        val nodes = rule.onAllNodes(hasText(text, substring = substring))
        return (0 until nodes.fetchSemanticsNodes().size).any { runCatching { nodes[it].assertIsDisplayed() }.isSuccess }
    }

    /** Scrolls the list of the visible tab until [text] is on screen. */
    private fun scrollTo(text: String) {
        // Vertical lists only: scrolling the pager would switch tabs.
        val lists = rule.onAllNodes(
            androidx.compose.ui.test.hasScrollToNodeAction() and
                androidx.compose.ui.test.SemanticsMatcher.keyIsDefined(
                    androidx.compose.ui.semantics.SemanticsProperties.VerticalScrollAxisRange,
                ),
        )
        val count = lists.fetchSemanticsNodes().size
        for (i in 0 until count) {
            runCatching {
                lists[i].assertIsDisplayed()
                lists[i].performScrollToNode(hasText(text, substring = true))
            }
            rule.waitForIdle()
            if (isVisible(text, substring = true)) return
        }
        throw AssertionError("could not scroll to $text")
    }

    /** Neighbouring tabs are composed too, so pick the node that is really on screen. */
    private fun clickVisible(text: String) {
        val nodes = rule.onAllNodes(hasText(text))
        for (i in 0 until nodes.fetchSemanticsNodes().size) {
            if (runCatching { nodes[i].assertIsDisplayed() }.isSuccess) {
                nodes[i].performClick()
                rule.waitForIdle()
                return
            }
        }
        throw AssertionError("nothing visible with text $text")
    }

    @Test
    fun emptyApp() {
        launch(history = emptyList())
        rule.onNodeWithText("Лог пуст.").assertIsDisplayed()
        shot("01-home-empty")
        tab("log"); shot("02-log-empty")
        tab("plot"); shot("03-plot-empty")
        tab("stat"); waitData { vm.report.value != null }; shot("04-stat-empty")
        tab("cfg"); shot("05-cfg-empty")
    }

    @Test
    fun homeScreen() {
        launch(history = sampleHistory(120).filterNot { it.date == TODAY.minusDays(3) })
        shot("10-home")
        scrollTo("14 дней")
        shot("11-home-scrolled")
        scrollTo("пропуски")
        shot("12-home-bottom")
    }

    @Test
    fun logScreen() {
        launch()
        tab("log")
        shot("20-log")
        rule.onNodeWithTag("log-list").performTouchInput { swipeUp() }
        rule.onNodeWithTag("log-list").performTouchInput { swipeUp() }
        shot("21-log-scrolled")
    }

    @Test
    fun plotScreen() {
        launch(history = sampleHistory(500))
        tab("plot")
        shot("30-plot")
        scrollTo("самочувствие")
        shot("31-plot-middle")
        scrollTo("календарь")
        shot("32-plot-calendar")
        scrollTo("plot --sleep")
        clickVisible("7д"); shot("33-plot-week")
        rule.onNodeWithTag("chart:длительность сна").performTouchInput {
            click(androidx.compose.ui.geometry.Offset(width * 0.4f, centerY))
        }
        shot("34-plot-week-selected")
        clickVisible("год"); shot("35-plot-year")
        clickVisible("всё"); shot("36-plot-all")
    }

    @Test
    fun reportScreen() {
        launch(history = sampleHistory(400))
        tab("stat")
        waitData { vm.report.value != null }
        shot("40-stat")
        scrollTo("динамика"); shot("41-stat-trend")
        scrollTo("периоды провалов"); shot("42-stat-slumps")
        scrollTo("что влияет"); shot("43-stat-factors")
        scrollTo("по дням недели"); shot("44-stat-weekdays")
        scrollTo("лучшая серия логов"); shot("45-stat-records")
        scrollTo("analyze --sleep")
        clickVisible("всё")
        waitData { vm.report.value?.window?.name == "ALL" }
        shot("46-stat-all")
    }

    @Test
    fun configScreen() {
        launch()
        tab("cfg")
        shot("50-cfg")
        scrollTo("rm -rf"); shot("51-cfg-bottom")
    }

    @Test
    fun accentColours() {
        for (accent in listOf(Accent.AMBER)) {
            launch(accent = accent)
            shot("52-home-${accent.key}")
            tab("plot"); shot("53-plot-${accent.key}")
        }
    }

    @Test
    fun addRecordForToday() {
        launch(history = sampleHistory(40, end = TODAY.minusDays(1)))
        val before = entries.size
        rule.onNodeWithTag("new-log").performClick()
        waitFor("editor")
        shot("60-editor-new")
        setRating("выспанность", 8)
        setRating("сонливость", 3)
        rule.onNodeWithTag("note").performScrollTo().performTextInput("спортзал вечером")
        shot("61-editor-filled")
        rule.onNodeWithTag("save").assertIsEnabled().performClick()
        waitData { entries.size == before + 1 }
        waitGone("editor")
        val added = entries.last()
        assertEquals(TODAY, added.date)
        assertEquals(8, added.rested)
        assertEquals(3, added.sleepy)
        assertEquals("спортзал вечером", added.note)
        waitFor("toast")
        shot("62-home-saved")
    }

    @Test
    fun wheelsChangeTheTime() {
        launch(history = emptyList())
        rule.onNodeWithTag("new-log").performClick()
        waitFor("editor")
        // Spin by touch, then set exact values through accessibility actions.
        rule.onNodeWithTag("wheel:отбой, часы").performTouchInput { swipeUp(startY = bottom * 0.75f, endY = bottom * 0.3f, durationMillis = 600) }
        rule.waitForIdle()
        rule.onNodeWithTag("save").performClick()
        waitData { entries.size == 1 }
        assertNotEquals(hm(23), entries.single().bed)
        assertEquals(hm(7), entries.single().wake)
        val spun = entries.single().bed
        assertTrue("bed=$spun", spun % 60 == 0)

        rule.waitUntil(15_000) { (vm.ui.value as UiState.Ready).state.data.entries.size == 1 }
        waitGone("editor")
        rule.onNodeWithTag("last-night").performClick()
        waitFor("editor")
        rule.onNodeWithTag("wheel:отбой, часы").performSemanticsAction(SemanticsActions.SetProgress) { it(1f) }
        rule.waitForIdle()
        rule.onNodeWithTag("wheel:отбой, минуты").performSemanticsAction(SemanticsActions.SetProgress) { it(3f) }
        rule.waitForIdle()
        rule.onNodeWithTag("wheel:подъём, часы").performSemanticsAction(SemanticsActions.SetProgress) { it(9f) }
        rule.waitForIdle()
        rule.onNodeWithText("сейчас").performClick()
        rule.waitForIdle()
        rule.onNodeWithText("цель").performClick()
        rule.waitForIdle()
        shot("63-editor-edit")
        rule.onNodeWithTag("save").performClick()
        waitData { entries.single().bed == hm(1, 15) }
        // The "goal" chip brought the wake wheels back to 07:00.
        assertEquals(hm(7), entries.single().wake)
        assertEquals(1, entries.size)
    }

    @Test
    fun editDeleteAndUndo() {
        launch(history = sampleHistory(20))
        val before = entries.toList()
        val target = before.last { it.date == TODAY }
        tab("log")
        rule.onAllNodesWithTag("entry:$TODAY").onFirst().performClick()
        waitFor("editor")
        shot("64-editor-existing")
        rule.onNodeWithTag("delete").performScrollTo().performClick()
        screenShot("65-confirm-delete")
        rule.onNodeWithText("удалить").performClick()
        waitData { entries.size == before.size - 1 }
        assertNull(entries.firstOrNull { it.id == target.id })
        waitFor("toast")
        rule.onNodeWithText("undo").performClick()
        waitData { entries.size == before.size }
        assertEquals(target.copy(updatedAt = 0), entries.first { it.id == target.id }.copy(updatedAt = 0))
    }

    @Test
    fun leavingAnEditedFormAsksFirst() {
        launch()
        val before = entries.toList()
        rule.onNodeWithTag("new-log").performClick()
        waitFor("editor")
        // Untouched form closes without questions.
        rule.onNodeWithTag("close").performClick()
        waitGone("editor")
        rule.onNodeWithTag("new-log").performClick()
        waitFor("editor")
        setRating("выспанность", 5)
        rule.activityRule.scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
        rule.waitForIdle()
        rule.onNodeWithText("выйти").performClick()
        waitGone("editor")
        assertEquals(before, entries)
    }

    @Test
    fun calendarAndOverlapWarning() {
        launch(history = sampleHistory(40))
        rule.onNodeWithTag("new-log").performClick()
        waitFor("editor")
        rule.onNodeWithTag("date").performClick()
        screenShot("66-calendar")
        rule.onNodeWithText("сегодня").performClick()
        rule.waitForIdle()
        shot("67-editor-overlap")
        val before = entries.size
        rule.onNodeWithTag("save").performClick()
        rule.waitForIdle()
        screenShot("68-confirm-overlap")
        assertEquals(before, entries.size)
        rule.onNodeWithText("сохранить").performClick()
        waitData { entries.size == before + 1 }
    }

    @Test
    fun sleepinessCanBeAddedFromHome() {
        launch(history = sampleHistory(20))
        assertNull(entries.last { it.date == TODAY && it.bed > hm(18) || it.date == TODAY && it.bed < hm(6) }.sleepy)
        setRatingOnHome(6)
        waitData { entries.any { it.date == TODAY && it.sleepy == 6 } }
        waitGone("rating:сонливость сейчас")
        shot("13-home-after-sleepiness")
    }

    private fun setRatingOnHome(value: Int) {
        rule.onNodeWithTag("rating:сонливость сейчас").performTouchInput {
            click(androidx.compose.ui.geometry.Offset(width * (value + 0.5f) / 11f, centerY))
        }
    }

    @Test
    fun exportThenImportThroughFiles() {
        launch(history = sampleHistory(50))
        val file = File(context.cacheDir, "export.json").apply { writeText("x".repeat(200_000)) }
        val original = entries.toList()
        rule.runOnIdle { vm.exportTo(Uri.fromFile(file)) }
        waitData { !vm.busy.value && toasts.isNotEmpty() }
        assertTrue(toasts.last().text, toasts.last().text.startsWith("export ✓"))
        // The longer old content must be gone completely.
        assertEquals(original, SaveFile.decode(file.readText()).entries)

        tab("cfg")
        runBlocking { repo.deleteAll() }
        waitData { (vm.ui.value as UiState.Ready).state.data.entries.isEmpty() }
        rule.runOnIdle { vm.prepareImport(Uri.fromFile(file)) }
        waitData { vm.importPreview.value != null && !vm.busy.value }
        screenShot("70-import-dialog")
        rule.onNodeWithTag("merge").performClick()
        waitData { entries.size == original.size }
        // Records that had been deleted come back marked as new, so only edit times differ.
        assertEquals(original.map { it.copy(updatedAt = 0) }, entries.map { it.copy(updatedAt = 0) })
        val restored = entries

        val broken = File(context.cacheDir, "broken.json").apply { writeText("{ nope") }
        waitData { !vm.busy.value }
        rule.runOnIdle { vm.prepareImport(Uri.fromFile(broken)) }
        waitData { toasts.any { it.isError } }
        assertNull(vm.importPreview.value)
        assertEquals(restored, entries)
    }

    @Test
    fun backupsAndWipe() {
        launch(history = sampleHistory(30))
        val before = entries.size
        tab("cfg")
        scrollTo("rm -rf")
        rule.onNodeWithText("rm -rf  удалить все записи").performClick()
        rule.onNodeWithTag("wipe-confirm").assertIsNotEnabled()
        rule.onNodeWithTag("wipe-input").performTextInput("rm")
        screenShot("71-wipe-dialog")
        rule.onNodeWithTag("wipe-confirm").performClick()
        waitData { entries.isEmpty() && !vm.busy.value }
        scrollTo("локальные бэкапы")
        rule.onNodeWithTag("backups").performClick()
        waitData { vm.backups.value != null }
        screenShot("72-backups")
        rule.onNodeWithText("перед удалением всего").performClick()
        rule.onNodeWithText("вернуть").performClick()
        waitData { entries.size == before }
    }


    @Test
    fun closeButtonOnAnEditedFormAsksFirst() {
        launch()
        rule.onNodeWithTag("new-log").performClick()
        waitFor("editor")
        setRating("выспанность", 5)
        rule.onNodeWithTag("close").performClick()
        rule.onNodeWithText("остаться").performClick()
        rule.onNodeWithTag("editor").assertIsDisplayed()
        rule.onNodeWithText("cancel").performClick()
        rule.onNodeWithText("выйти").performClick()
        waitGone("editor")
    }

    @Test
    fun settingsAreSaved() {
        launch()
        tab("cfg")
        val settings = { (repo.state.value as RepoState.Ready).data.settings }
        fun wheel(name: String, index: Float) {
            rule.onNodeWithTag("wheel:$name").performSemanticsAction(SemanticsActions.SetProgress) { it(index) }
            rule.waitForIdle()
        }
        wheel("желаемый отбой, часы", 0f)
        wheel("желаемый отбой, минуты", 6f)
        wheel("желаемый подъём, часы", 9f)
        waitData { settings().targetBed == hm(0, 30) && settings().targetWake == hm(9) }
        rule.onNodeWithText("=> 8ч 30м сна").assertIsDisplayed()

        // Spinning by touch is saved too.
        rule.onNodeWithTag("wheel:желаемый подъём, часы").performTouchInput {
            swipeUp(startY = bottom * 0.75f, endY = bottom * 0.3f, durationMillis = 600)
        }
        waitData { settings().targetWake != hm(9) }
        assertEquals(hm(0, 30), settings().targetBed)

        scrollTo("шаг минут")
        rule.onNodeWithContentDescription("цвет cyan").performClick()
        waitData { settings().accent == Accent.CYAN }
        scrollTo("шаг минут")
        clickVisible("анимации")
        waitData { settings().animations }
        clickVisible("виброотклик")
        waitData { !settings().haptics }
        shot("54-cfg-changed")
    }

    @Test
    fun wheelFollowsQuickShortcutPresses() {
        launch(history = emptyList())
        rule.onNodeWithTag("new-log").performClick()
        waitFor("editor")
        // The test clock says 18:00; press "now" and "goal" back to back, mid animation.
        rule.mainClock.autoAdvance = false
        rule.onNodeWithText("сейчас").performClick()
        rule.mainClock.advanceTimeBy(80)
        rule.onNodeWithText("цель").performClick()
        rule.mainClock.advanceTimeBy(80)
        rule.onNodeWithText("сейчас").performClick()
        rule.mainClock.autoAdvance = true
        rule.waitForIdle()
        shot("69-editor-now")
        rule.onNodeWithTag("save").performClick()
        waitData { entries.size == 1 }
        assertEquals(hm(18), entries.single().wake)
    }

    @Test
    fun tenYearsOfRecords() {
        val history = sampleHistory(3650)
        launch(history = history)
        tab("log"); shot("91-years-log")
        tab("plot")
        clickVisible("всё"); shot("92-years-plot")
        tab("stat"); waitData { vm.report.value != null }
        clickVisible("всё")
        waitData { vm.report.value?.window?.name == "ALL" }
        shot("93-years-stat")
        tab("home")
        assertEquals(history.size, entries.size)
    }

    @Test
    fun updateIsAnnouncedAndCanBeSkipped() {
        github.code = 200
        github.body = releaseJson("v1.2.0")
        launch(history = sampleHistory(30))
        waitData { vm.updateStatus.value.notice != null }
        waitFor("update-notice")
        waitFor("cfg-badge")
        shot("14-home-update")
        rule.onNodeWithText("подробнее").performClick()
        screenShot("73-update-dialog")
        rule.onNodeWithTag("update-download").performClick()
        rule.waitForIdle()
        val intent = org.robolectric.Shadows.shadowOf(context).nextStartedActivity
        assertEquals(
            "https://github.com/Camokas/SleepLog/releases/download/v1.2.0/sleeplog.apk",
            intent.dataString,
        )
        rule.onNodeWithText("позже").performClick()
        rule.onNodeWithText("пропустить").performClick()
        waitGone("update-notice")
        waitGone("cfg-badge")
        tab("cfg")
        scrollTo("проверить обновления")
        shot("55-cfg-update")
        rule.onNodeWithTag("update-check").performClick()
        waitData { vm.updateStatus.value.message != null && !vm.updateStatus.value.checking }
        waitFor("cfg-badge")
    }

    @Test
    fun connectingDropboxThroughTheScreen() {
        val fake = FakeDropbox().also { dropbox = it }
        launch(history = sampleHistory(15))
        tab("cfg")
        scrollTo("подключить Dropbox")
        shot("56-cfg-sync-off")
        rule.onNodeWithTag("dropbox-connect").performClick()
        rule.onNodeWithTag("app-key").performTextInput("testappkey12345")
        screenShot("74-auth-dialog")
        rule.onNodeWithTag("auth-open").performScrollTo().performClick()
        waitData { vm.syncStatus.value.signingIn && !vm.syncStatus.value.busy }
        val url = org.robolectric.Shadows.shadowOf(context).nextStartedActivity.dataString!!
        fake.challenge = url.substringAfter("code_challenge=").substringBefore('&')
        rule.onNodeWithTag("auth-code").performScrollTo().performTextInput("good-code")
        rule.onNodeWithTag("auth-finish").performScrollTo().performClick()
        waitData { vm.syncStatus.value.linked && vm.syncStatus.value.lastSyncAt != null && !vm.syncStatus.value.busy }
        waitGone("auth-code")
        rule.onNodeWithTag("sync-line").assertExists()
        scrollTo("отключить Dropbox")
        shot("57-cfg-sync-on")
        assertEquals(entries, SaveFile.decode(String(fake.file!!)).entries)

        // A record added on the phone reaches Dropbox by itself.
        val before = entries.size
        tab("home")
        rule.onNodeWithTag("new-log").performClick()
        waitFor("editor")
        rule.onNodeWithTag("date").performClick()
        rule.onNodeWithText("сегодня").performClick()
        rule.onNodeWithTag("save").performClick()
        rule.waitForIdle()
        if (rule.onAllNodes(hasText("сохранить")).fetchSemanticsNodes().isNotEmpty()) {
            rule.onNodeWithText("сохранить").performClick()
        }
        waitData { entries.size == before + 1 }
        waitData { SaveFile.decode(String(fake.file!!)).entries.size == before + 1 }

        tab("cfg")
        scrollTo("отключить Dropbox")
        tapSetting(rule.onNodeWithText("отключить Dropbox"))
        rule.onNodeWithText("отключить").performClick()
        waitData { !vm.syncStatus.value.linked }
        assertEquals(before + 1, entries.size)
    }

    @Test
    fun encryptionThroughTheScreen() {
        val fake = FakeDropbox().also { dropbox = it }
        vault = fake.signedInVault()
        launch(history = sampleHistory(10))
        waitData { fake.file != null && !vm.syncStatus.value.busy }
        assertNull(SyncCrypto.envelope(fake.file!!))
        fun settled(mode: Encryption) = waitData {
            val s = vm.syncStatus.value
            !s.busy && s.encryption == mode && !s.needsPassword
        }
        fun type(tag: String, text: String) {
            // A dialog is a window of its own and appears a frame later.
            waitFor(tag)
            rule.onNodeWithTag(tag).performScrollTo().performTextInput(text)
        }
        fun submit() {
            rule.onNodeWithTag("password-submit").performScrollTo().performClick()
            rule.waitForIdle()
        }
        tab("cfg")
        scrollTo("включить шифрование")
        tapSetting(rule.onNodeWithTag("enable-encryption"))
        type("password", "secret passphrase")
        rule.onNodeWithTag("password-submit").assertIsNotEnabled()
        type("password-repeat", "secret passphrase")
        screenShot("76-password-new")
        submit()
        settled(Encryption.ON)
        assertTrue(SyncCrypto.envelope(fake.file!!) != null)
        scrollTo("сменить пароль")
        shot("59-cfg-encrypted")

        tapSetting(rule.onNodeWithTag("change-password"))
        type("password", "another passphrase")
        type("password-repeat", "another passphrase")
        val before = SyncCrypto.envelope(fake.file!!)!!.salt
        submit()
        waitData { !SyncCrypto.envelope(fake.file!!)!!.salt.contentEquals(before) && !vm.syncStatus.value.busy }

        scrollTo("сменить пароль")
        tapSetting(rule.onNodeWithTag("disable-encryption"))
        screenShot("77-decrypt-confirm")
        rule.onAllNodes(hasText("выключить")).let { nodes ->
            // The dialog's button is the last one with this label.
            nodes[nodes.fetchSemanticsNodes().size - 1].performClick()
        }
        settled(Encryption.OFF)
        assertNull(SyncCrypto.envelope(fake.file!!))
    }

    @Test
    fun anEncryptedCloudAsksForThePasswordOnScreen() {
        val fake = FakeDropbox().also { dropbox = it }
        vault = fake.signedInVault()
        val key = SyncCrypto.derive("secret passphrase", SyncCrypto.newSalt(), 100_000)
        val theirs = listOf(dev.sleeplog.entry(TODAY.minusDays(100), id = "from-cloud"))
        fake.put(SyncCrypto.encrypt(SaveFile.encode(theirs, dev.sleeplog.core.Settings()).toByteArray(), key))
        launch(history = sampleHistory(10))
        val count = entries.size
        waitData { vm.syncStatus.value.needsPassword && !vm.syncStatus.value.busy }
        waitFor("sync-attention")
        rule.onNodeWithTag("sync-attention").performClick()
        scrollTo("забыл пароль")
        shot("59b-cfg-need-password")
        tapSetting(rule.onNodeWithTag("enter-password"))
        rule.onNodeWithTag("password").performTextInput("secret passphrase")
        screenShot("78-password-unlock")
        rule.onNodeWithTag("password-submit").performScrollTo().performClick()
        waitData { entries.size == count + 1 && !vm.syncStatus.value.busy }
        waitData { vm.syncStatus.value.encryption == Encryption.ON && !vm.syncStatus.value.needsPassword }
    }

    @Test
    @Config(qualifiers = "w320dp-h640dp-xhdpi", fontScale = 1.3f)
    fun syncAndUpdatesOnASmallScreen() {
        val fake = FakeDropbox().also { dropbox = it }
        github.code = 200
        github.body = releaseJson("v1.2.0")
        launch(history = sampleHistory(10))
        waitData { vm.updateStatus.value.notice != null }
        waitFor("update-notice")
        shot("88-small-update")
        tab("cfg")
        scrollTo("подключить Dropbox")
        shot("89-small-sync")
        rule.onNodeWithTag("dropbox-connect").performClick()
        screenShot("89b-small-auth")
        rule.onNodeWithTag("auth-finish").performScrollTo()
        screenShot("89c-small-auth-bottom")
        assertTrue(fake.file == null)
    }

    @Test
    fun largeSyncChangeIsPutToTheUser() {
        val fake = FakeDropbox().also { dropbox = it }
        vault = fake.signedInVault()
        launch(history = sampleHistory(20))
        waitData { fake.file != null && !vm.syncStatus.value.busy }
        val count = entries.size
        // Someone replaced the cloud copy: every record is marked deleted.
        val gone = entries.associate { it.id to clock.millis() + 1000 }
        fake.put(SaveFile.encode(emptyList(), dev.sleeplog.core.Settings(), deleted = gone).toByteArray())
        rule.runOnIdle { vm.syncNow() }
        waitData { vm.syncStatus.value.question != null && !vm.syncStatus.value.busy }
        waitFor("choice-phone")
        screenShot("75-sync-question")
        assertEquals(count, entries.size)
        rule.onNodeWithText("не сейчас").performClick()
        waitFor("sync-attention")
        shot("15-home-sync-attention")
        rule.onNodeWithTag("sync-attention").performClick()
        scrollTo("разобраться")
        shot("58-cfg-sync-question")
        rule.onNodeWithTag("sync-resolve").performClick()
        rule.onNodeWithTag("choice-phone").performScrollTo().performClick()
        waitData { vm.syncStatus.value.question == null && !vm.syncStatus.value.busy }
        waitData { SaveFile.decode(String(fake.file!!)).entries.size == count }
        assertEquals(count, entries.size)
    }

    @Test
    fun swipingBetweenTabs() {
        launch()
        rule.onNodeWithTag("tab:home").assertIsDisplayed()
        rule.onRoot().performTouchInput { swipeLeft() }
        rule.waitForIdle()
        rule.onNodeWithText("cat sleep.log").assertIsDisplayed()
        // Back returns to the first tab instead of closing the app.
        rule.activityRule.scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
        rule.waitForIdle()
        rule.onNodeWithText("sleeplog status").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "w320dp-h640dp-xhdpi", fontScale = 1.3f)
    fun smallScreenWithLargeFont() {
        launch(history = sampleHistory(200))
        shot("80-small-home")
        tab("log"); shot("81-small-log")
        tab("plot"); shot("82-small-plot")
        tab("stat"); waitData { vm.report.value != null }; shot("83-small-stat")
        scrollTo("что влияет"); shot("84-small-factors")
        tab("cfg"); shot("85-small-cfg")
        tab("home")
        rule.onNodeWithTag("new-log").performClick()
        waitFor("editor")
        shot("86-small-editor")
        rule.onNodeWithTag("rating:выспанность").performScrollTo()
        shot("87-small-editor-rating")
    }

    @Test
    fun animationsDoNotBlockTheApp() {
        rule.mainClock.autoAdvance = false
        context.deleteDatabase(SleepRepository.DB_NAME)
        File(context.filesDir, "backups").deleteRecursively()
        repo = SleepRepository(context, scope, clock = clock)
        runBlocking {
            repo.load()
            repo.state.first { it is RepoState.Ready }
            repo.save(entry(rested = 7))
        }
        vm = viewModel()
        rule.setContent { AppRoot(vm) }
        fun settle() = repeat(40) { rule.mainClock.advanceTimeBy(100); Thread.sleep(10) }
        settle()
        rule.onNodeWithTag("last-night").assertIsDisplayed()
        rule.onNodeWithTag("new-log").performClick()
        settle()
        rule.onNodeWithTag("editor").assertIsDisplayed()
        rule.onNodeWithTag("close").performClick()
        settle()
        rule.onNodeWithTag("tab:plot").performClick()
        settle()
        rule.onRoot().captureRoboImage("build/screenshots/90-animated-plot.png")
    }
}

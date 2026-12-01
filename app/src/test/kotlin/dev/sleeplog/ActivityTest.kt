package dev.sleeplog

import android.os.Looper
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.test.core.app.ApplicationProvider
import dev.sleeplog.data.RepoState
import dev.sleeplog.net.HttpTransport
import dev.sleeplog.sync.TokenVault
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** The real application, but without a network or the device keystore. */
class OfflineSleepApp : SleepApp() {
    override fun createTransport(): HttpTransport = OfflineTransport
    override fun createVault(name: String): TokenVault = MemoryVault()
}

/** The real activity with the real application wiring and the default ViewModel factory. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = OfflineSleepApp::class, qualifiers = "w393dp-h851dp-xxhdpi")
class ActivityTest {
    @get:Rule
    val rule = createAndroidComposeRule<MainActivity>()

    private val repo get() = ApplicationProvider.getApplicationContext<SleepApp>().repository

    @After
    fun close() = kotlinx.coroutines.runBlocking { repo.close() }

    private fun await(condition: () -> Boolean) {
        rule.waitUntil(15_000) {
            shadowOf(Looper.getMainLooper()).idle()
            condition()
        }
        rule.waitForIdle()
    }

    private fun present(tag: String) = rule.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()

    @Test
    fun halfFilledFormSurvivesRecreationAndSaves() {
        await { present("new-log") }
        rule.onNodeWithTag("new-log").performClick()
        await { present("editor") }
        rule.onNodeWithTag("rating:выспанность").performScrollTo()
        rule.onNodeWithTag("rating:выспанность").performTouchInput { click(Offset(width * 7.5f / 11f, centerY)) }
        rule.onNodeWithTag("note").performScrollTo()
        rule.onNodeWithTag("note").performTextInput("не потеряйся")
        rule.waitForIdle()

        // Rotation, theme change, or the system reclaiming memory.
        rule.activityRule.scenario.recreate()
        await { present("editor") }
        rule.onNodeWithTag("rating:выспанность")
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "7 из 10"))

        rule.onNodeWithTag("save").performClick()
        await { (repo.state.value as? RepoState.Ready)?.data?.entries?.size == 1 }
        await { !present("editor") }
        val saved = (repo.state.value as RepoState.Ready).data.entries.single()
        assertEquals(7, saved.rested)
        assertEquals("не потеряйся", saved.note)
    }
}

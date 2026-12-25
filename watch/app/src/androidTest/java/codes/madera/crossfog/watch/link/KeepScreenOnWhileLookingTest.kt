package codes.madera.crossfog.watch.link

import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import codes.madera.crossfog.watch.presentation.ui.KeepScreenOnEffect
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class KeepScreenOnWhileLookingTest {
    @get:Rule val composeRule = createAndroidComposeRule<ComponentActivity>()

    private val look = MutableStateFlow<Int?>(null)
    private var isAmbient by mutableStateOf(false)
    private var isPairingScreen by mutableStateOf(false)

    @Before
    fun before() {
        composeRule.mainClock.autoAdvance = false
        composeRule.setContent {
            KeepScreenOnWhileLooking(look, isAmbient)
            if (isPairingScreen) KeepScreenOnEffect()
        }
        pass(FRAMES_MS)
    }

    private fun pass(ms: Long) {
        composeRule.mainClock.advanceTimeBy(ms)
        composeRule.waitForIdle()
    }

    private fun set(what: () -> Unit) {
        composeRule.runOnUiThread(what)
        pass(FRAMES_MS)
    }

    private fun assertKeepsOn(
        expected: Boolean,
        what: String,
    ) = composeRule.runOnUiThread { assertEquals(what, expected, composeRule.activity.window.decorView.keepScreenOn) }

    @Test
    fun theScreenStaysOnWhileItLooksAndNoLonger() {
        assertKeepsOn(false, "before")
        set { look.value = 1 }
        assertKeepsOn(true, "while it looks")
        set { look.value = null }
        assertKeepsOn(false, "after")
    }

    @Test
    fun itStaysOnForAtMost30SecondsOfEachLook() {
        repeat(2) {
            set { look.value = 1 }
            pass(LOOKING_SCREEN_MS - 2 * FRAMES_MS)
            assertKeepsOn(true, "just before")
            pass(2 * FRAMES_MS)
            assertKeepsOn(false, "after the 30 s")
            set { look.value = null }
        }
    }

    @Test
    fun aLookRightAfterAnotherHasItsOwn30Seconds() {
        set { look.value = 1 }
        pass(LOOKING_SCREEN_MS - 2 * FRAMES_MS)
        set { look.value = 2 }
        pass(LOOKING_SCREEN_MS - 2 * FRAMES_MS)
        assertKeepsOn(true, "just before")
        pass(2 * FRAMES_MS)
        assertKeepsOn(false, "after the 30 s")
    }

    @Test
    fun ambientLetsItGoDark() {
        set { look.value = 1 }
        set { isAmbient = true }
        assertKeepsOn(false, "in ambient")
        set { isAmbient = false }
        assertKeepsOn(true, "out of it")
    }

    /** The pairing screen is still there as the look for the new phone begins, and either can be the first to go. */
    @Test
    fun neitherItNorThePairingScreenKeepsWhatTheOtherHasSet() {
        for (lookEndsFirst in listOf(true, false)) {
            set { isPairingScreen = true }
            set { look.value = 1 }
            val ends = listOf({ look.value = null }, { isPairingScreen = false })
            for (end in if (lookEndsFirst) ends else ends.reversed()) set(end)
            assertKeepsOn(false, "after both")
            composeRule.runOnUiThread {
                val flags = composeRule.activity.window.attributes.flags
                assertEquals("the window", 0, flags and WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }
        }
    }

    private companion object {
        const val FRAMES_MS = 100L
    }
}

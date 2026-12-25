package codes.madera.crossfog.watch.link

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertHasNoClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import codes.madera.crossfog.watch.R
import codes.madera.crossfog.watch.presentation.design.theme.GlanceMapTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class LinkSettingsRowTest {
    @get:Rule
    val compose = createComposeRule()

    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private var opened = 0

    private fun draw(
        waitingWalks: Int,
        status: WatchLinkStatus? = WatchLinkStatus(paired = false, asideWalks = 0),
    ) {
        compose.setContent {
            GlanceMapTheme { LinkSettingsContent(LinkRowValues(status, WaitingWalks(waitingWalks)), onOpenPairing = { opened++ }) }
        }
    }

    private fun waitingLine(count: Int) = context.getString(R.string.settings_link_walks_not_ready, count.toString())

    private fun node(id: Int) = compose.onNodeWithText(context.getString(id))

    @Test
    fun oneWaitingWalkIsShown() {
        draw(waitingWalks = 1)
        compose.onNodeWithText(waitingLine(1)).assertIsDisplayed()
    }

    @Test
    fun theCountIsShownWhenTheLinkDoesNotBuild() {
        draw(waitingWalks = 1, status = null)
        node(R.string.settings_link).assertIsDisplayed()
        compose.onNodeWithText(waitingLine(1)).assertIsDisplayed()
    }

    @Test
    fun aLinkThatDoesNotBuildHasNothingToTap() {
        draw(waitingWalks = 1, status = null)
        node(R.string.settings_link).assertHasNoClickAction()
        node(R.string.settings_link_not_paired).assertDoesNotExist()
        node(R.string.settings_link_paired).assertDoesNotExist()
    }

    @Test
    fun noWaitingWalkShowsNoLine() {
        draw(waitingWalks = 0)
        node(R.string.settings_link).assertIsDisplayed()
        compose.onNodeWithText(waitingLine(0)).assertDoesNotExist()
    }

    @Test
    fun theChipOpensThePairingAndTheWalksStayUnderIt() {
        draw(waitingWalks = 1, status = WatchLinkStatus(paired = true, asideWalks = 2))
        node(R.string.settings_link_paired).assertIsDisplayed()
        compose.onNodeWithText(context.getString(R.string.settings_link_walks_not_sent, 2)).assertIsDisplayed()
        compose.onNodeWithText(waitingLine(1)).assertIsDisplayed().assertHasNoClickAction()
        node(R.string.settings_link).assertHasClickAction().performClick()
        assertEquals(1, opened)
    }

    /** The settings may never have left the screen, as when the watch face was shown in between. */
    @Test
    fun itReadsAgainWhenTheUserComesBack() {
        val owner =
            object : LifecycleOwner {
                override val lifecycle = LifecycleRegistry(this)
            }
        var paired = false
        compose.runOnUiThread { owner.lifecycle.currentState = Lifecycle.State.RESUMED }
        compose.setContent {
            CompositionLocalProvider(LocalLifecycleOwner provides owner) {
                GlanceMapTheme { LinkSettingsRow(attemptsOver = 0, {}) { LinkRowValues(WatchLinkStatus(paired, 0), WaitingWalks(0)) } }
            }
        }
        awaitText(R.string.settings_link_not_paired)
        paired = true
        compose.runOnUiThread { owner.lifecycle.currentState = Lifecycle.State.CREATED }
        node(R.string.settings_link_not_paired).assertIsDisplayed()
        compose.runOnUiThread { owner.lifecycle.currentState = Lifecycle.State.RESUMED }
        awaitText(R.string.settings_link_paired)
        node(R.string.settings_link_not_paired).assertDoesNotExist()
    }

    /** One that was left can clear or store a pin when the settings are back on the screen already. */
    @Test
    fun itReadsAgainOnceAPairingThatWasLeftIsOver() {
        var paired = true
        var attemptsOver by mutableStateOf(0)
        compose.setContent {
            GlanceMapTheme { LinkSettingsRow(attemptsOver, {}) { LinkRowValues(WatchLinkStatus(paired, 0), WaitingWalks(0)) } }
        }
        awaitText(R.string.settings_link_paired)
        paired = false
        attemptsOver++
        awaitText(R.string.settings_link_not_paired)
    }

    /** The row reads on another thread, which the test's own waiting knows nothing of. */
    private fun awaitText(id: Int) =
        compose.waitUntil(WAIT_MS) {
            compose.onAllNodesWithText(context.getString(id)).fetchSemanticsNodes().isNotEmpty()
        }
}

private const val WAIT_MS = 120_000L

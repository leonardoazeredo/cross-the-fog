package codes.madera.crossfog.watch.link

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import codes.madera.crossfog.watch.R
import codes.madera.crossfog.watch.presentation.design.theme.GlanceMapTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class LinkSettingsRowTest {
    @get:Rule
    val compose = createComposeRule()

    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    private fun draw(
        waitingWalks: Int,
        status: WatchLinkStatus? = WatchLinkStatus(paired = false, asideWalks = 0),
    ) {
        compose.setContent { GlanceMapTheme { LinkSettingsContent(LinkRowValues(status, WaitingWalks(waitingWalks))) } }
    }

    private fun waitingLine(count: Int) = context.getString(R.string.settings_link_walks_not_ready, count.toString())

    @Test
    fun oneWaitingWalkIsShown() {
        draw(waitingWalks = 1)
        compose.onNodeWithText(waitingLine(1)).assertIsDisplayed()
    }

    @Test
    fun theCountIsShownWhenTheLinkDoesNotBuild() {
        draw(waitingWalks = 1, status = null)
        compose.onNodeWithText(context.getString(R.string.settings_link)).assertIsDisplayed()
        compose.onNodeWithText(waitingLine(1)).assertIsDisplayed()
    }

    @Test
    fun noWaitingWalkShowsNoLine() {
        draw(waitingWalks = 0)
        compose.onNodeWithText(context.getString(R.string.settings_link)).assertIsDisplayed()
        compose.onNodeWithText(waitingLine(0)).assertDoesNotExist()
    }
}

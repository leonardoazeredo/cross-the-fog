package codes.madera.crossfog.watch.presentation.features.maps

import android.content.res.Resources
import android.os.ParcelFileDescriptor
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.Composable
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import codes.madera.crossfog.watch.presentation.design.theme.GlanceMapTheme
import codes.madera.crossfog.watch.presentation.features.gpx.GpxInspectionAStats
import codes.madera.crossfog.watch.presentation.features.gpx.GpxInspectionLeg
import codes.madera.crossfog.watch.presentation.features.gpx.InspectionABUiState
import codes.madera.crossfog.watch.presentation.features.gpx.InspectionAUiState
import codes.madera.crossfog.watch.test.SmallRoundWatch
import codes.madera.crossfog.watch.test.WearDeviceTestConfig
import codes.madera.crossfog.watch.test.withWearDeviceConfig
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

// The popup is a Dialog, which takes its density from the device and ignores a font scale override
// around it, so these tests set the device's own font scale before the activity starts.
@RunWith(AndroidJUnit4::class)
class GpxInspectionPopupResponsiveTest {
    @get:Rule
    val composeRule = createEmptyComposeRule()

    private lateinit var previousFontScale: String
    private var scenario: ActivityScenario<ComponentActivity>? = null

    @Before
    fun rememberFontScale() {
        previousFontScale = shell("settings get system font_scale")
    }

    @After
    fun restoreFontScale() {
        scenario?.close()
        if (previousFontScale == "null") {
            shell("settings delete system font_scale")
        } else {
            shell("settings put system font_scale $previousFontScale")
        }
    }

    @Test
    fun smallRoundLargestText_cutsNothingAndKeepsInspectionActionReachable() {
        showPopupA(SmallRoundWatch, LARGEST_FONT_SCALE, isMetric = true)

        assertNoTextIsCut("Dist km", "Ⓢ→Ⓐ", "Ⓐ→Ⓔ", "12.84", "123.45", "1,120", "4h30", "10h30")
        composeRule.onNodeWithText("ETA").assertIsDisplayed()
        composeRule
            .onNodeWithContentDescription("Add second point B")
            .assertIsDisplayed()
        composeRule
            .onNodeWithText("Add 2nd point (B)")
            .assertIsDisplayed()
            .assertHasClickAction()
            .assertHeightIsAtLeast(48.dp)
    }

    @Test
    fun smallRoundLargestTextInMilesAndFeet_cutsNothing() {
        showPopupA(SmallRoundWatch, LARGEST_FONT_SCALE, isMetric = false)

        assertNoTextIsCut("Dist mi", "Ⓢ→Ⓐ", "Ⓐ→Ⓔ", "7.98", "76.71", "3,675", "4h30", "10h30")
    }

    // The square layout uses larger text than the round one.
    @Test
    fun smallSquareLargestText_cutsNothing() {
        showPopupA(SmallRoundWatch.copy(isRound = false), LARGEST_FONT_SCALE, isMetric = true)

        assertNoTextIsCut("Dist km", "Ⓢ→Ⓐ", "Ⓐ→Ⓔ", "12.84", "123.45", "1,120", "4h30", "10h30")
    }

    @Test
    fun smallRoundDefaultText_cutsNothing() {
        showPopupA(SmallRoundWatch, fontScale = 1f, isMetric = true)

        assertNoTextIsCut("Dist km", "Ⓢ→Ⓐ", "Ⓐ→Ⓔ", "12.84", "123.45", "1,120", "4h30", "10h30")
    }

    @Test
    fun smallRoundLargestTextBetweenTwoPoints_cutsNothing() {
        show(SmallRoundWatch, LARGEST_FONT_SCALE) {
            GpxInspectionPopupAB(
                state =
                    InspectionABUiState(
                        trackTitle = "Long ridge route",
                        sToA = GpxInspectionLeg(12840.0, 364.0, 75.0, 16200.0),
                        aToB = GpxInspectionLeg(123450.0, 1120.0, 955.0, 37800.0),
                        bToE = GpxInspectionLeg(4660.0, 75.0, 1120.0, 7200.0),
                    ),
                onDismiss = {},
                isMetric = true,
            )
        }

        assertNoTextIsCut("Dist km", "Ⓢ→Ⓐ", "Ⓐ→Ⓑ", "Ⓑ→Ⓔ", "12.84", "123.45", "1,120", "10h30")
    }

    private fun showPopupA(
        config: WearDeviceTestConfig,
        fontScale: Float,
        isMetric: Boolean,
    ) = show(config, fontScale) {
        GpxInspectionPopupA(
            state =
                InspectionAUiState(
                    trackTitle = "Long ridge route",
                    a =
                        GpxInspectionAStats(
                            distanceFromStart = 12840.0,
                            elevationGainFromStart = 364.0,
                            elevationLossFromStart = 75.0,
                            durationFromStartSec = 16200.0,
                            distanceToEnd = 123450.0,
                            elevationGainToEnd = 1120.0,
                            elevationLossToEnd = 1120.0,
                            durationToEndSec = 37800.0,
                        ),
                ),
            onDismiss = {},
            onSelectB = {},
            isMetric = isMetric,
        )
    }

    private fun show(
        config: WearDeviceTestConfig,
        fontScale: Float,
        content: @Composable () -> Unit,
    ) {
        shell("settings put system font_scale $fontScale")
        composeRule.waitUntil(5_000) { Resources.getSystem().configuration.fontScale == fontScale }
        scenario =
            ActivityScenario.launch(ComponentActivity::class.java).also { launched ->
                launched.onActivity { activity ->
                    activity.setContent {
                        withWearDeviceConfig(config = config.copy(fontScale = fontScale)) {
                            GlanceMapTheme { content() }
                        }
                    }
                }
            }
        composeRule.waitForIdle()
    }

    private fun assertNoTextIsCut(vararg expected: String) {
        val nodes =
            composeRule
                .onAllNodes(
                    SemanticsMatcher.keyIsDefined(SemanticsActions.GetTextLayoutResult),
                    useUnmergedTree = true,
                ).fetchSemanticsNodes()
        val shown = mutableSetOf<String>()
        val cut = mutableListOf<String>()
        composeRule.runOnUiThread {
            nodes.forEach { node ->
                val results = mutableListOf<TextLayoutResult>()
                node.config
                    .getOrNull(SemanticsActions.GetTextLayoutResult)
                    ?.action
                    ?.invoke(results)
                val layout = results.single()
                val text = layout.layoutInput.text.text
                shown += text
                val ellipsized = (0 until layout.lineCount).any { layout.isLineEllipsized(it) }
                val clippedByParent = node.boundsInRoot.width < node.size.width
                if (layout.hasVisualOverflow || ellipsized || clippedByParent) cut += text
            }
        }
        assertEquals("cut text", emptyList<String>(), cut)
        assertEquals("missing text", emptyList<String>(), expected.filterNot { it in shown })
    }

    private fun shell(command: String): String =
        ParcelFileDescriptor
            .AutoCloseInputStream(
                InstrumentationRegistry
                    .getInstrumentation()
                    .uiAutomation
                    .executeShellCommand(command),
            ).bufferedReader()
            .use { it.readText().trim() }

    private companion object {
        // The largest font size the watch's display settings offer.
        const val LARGEST_FONT_SCALE = 1.24f
    }
}

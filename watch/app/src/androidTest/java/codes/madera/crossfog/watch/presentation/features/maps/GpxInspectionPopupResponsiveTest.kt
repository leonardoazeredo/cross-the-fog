package codes.madera.crossfog.watch.presentation.features.maps

import android.content.res.Resources
import android.os.ParcelFileDescriptor
import android.os.SystemClock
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
import org.junit.AfterClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.BeforeClass
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

// The popup is a Dialog, which takes its density from the device and ignores a font scale override
// around it, so these tests set the device's own font scale before the activity starts.
@RunWith(AndroidJUnit4::class)
class GpxInspectionPopupResponsiveTest {
    @get:Rule
    val composeRule = createEmptyComposeRule()

    private var scenario: ActivityScenario<ComponentActivity>? = null

    @After
    fun closeScreen() {
        scenario?.close()
    }

    @Test
    fun smallRoundLargestText_cutsNothingAndKeepsInspectionActionReachable() {
        showPopupA(SmallRoundWatch, LARGEST_FONT_SCALE, isMetric = true)

        assertNoTextIsCut(
            LARGEST_FONT_SCALE,
            smallestTextSp = 8.5f,
            "Dist km",
            "Ⓢ→Ⓐ",
            "Ⓐ→Ⓔ",
            "12.84",
            "123.45",
            "1,120",
            "4h30",
            "10h30",
        )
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

        assertNoTextIsCut(
            LARGEST_FONT_SCALE,
            smallestTextSp = 9f,
            "Dist mi",
            "Ⓢ→Ⓐ",
            "Ⓐ→Ⓔ",
            "7.98",
            "76.71",
            "3,675",
            "4h30",
            "10h30",
        )
    }

    // The square layout uses larger text than the round one.
    @Test
    fun smallSquareLargestText_cutsNothing() {
        showPopupA(SmallRoundWatch.copy(isRound = false), LARGEST_FONT_SCALE, isMetric = true)

        assertNoTextIsCut(
            LARGEST_FONT_SCALE,
            smallestTextSp = 9f,
            "Dist km",
            "Ⓢ→Ⓐ",
            "Ⓐ→Ⓔ",
            "12.84",
            "123.45",
            "1,120",
            "4h30",
            "10h30",
        )
    }

    @Test
    fun smallRoundDefaultText_cutsNothing() {
        showPopupA(SmallRoundWatch, fontScale = 1f, isMetric = true)

        assertNoTextIsCut(
            1f,
            smallestTextSp = 10f,
            "Dist km",
            "Ⓢ→Ⓐ",
            "Ⓐ→Ⓔ",
            "12.84",
            "123.45",
            "1,120",
            "4h30",
            "10h30",
        )
        assertLeftToRight("Dist km", "↑ m", "↓ m", "ETA")
        assertLeftToRight("Ⓢ→Ⓐ", "12.84", "364", "75", "4h30")
        assertLeftToRight("Ⓐ→Ⓔ", "123.45", "1,120", "1,087", "10h30")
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
                        bToE = GpxInspectionLeg(4660.0, 88.0, 1087.0, 7200.0),
                    ),
                onDismiss = {},
                isMetric = true,
            )
        }

        assertNoTextIsCut(
            LARGEST_FONT_SCALE,
            smallestTextSp = 8.5f,
            "Dist km",
            "Ⓢ→Ⓐ",
            "Ⓐ→Ⓑ",
            "Ⓑ→Ⓔ",
            "12.84",
            "123.45",
            "1,120",
            "10h30",
        )
        assertLeftToRight("Dist km", "↑ m", "↓ m", "ETA")
        assertLeftToRight("Ⓢ→Ⓐ", "12.84", "364", "75", "4h30")
        assertLeftToRight("Ⓐ→Ⓑ", "123.45", "1,120", "955", "10h30")
        assertLeftToRight("Ⓑ→Ⓔ", "4.66", "88", "1,087", "2h")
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
                            elevationLossToEnd = 1087.0,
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
        setDeviceFontScale(fontScale)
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

    private fun assertNoTextIsCut(
        fontScale: Float,
        smallestTextSp: Float,
        vararg expected: String,
    ) {
        val nodes =
            composeRule
                .onAllNodes(
                    SemanticsMatcher.keyIsDefined(SemanticsActions.GetTextLayoutResult),
                    useUnmergedTree = true,
                ).fetchSemanticsNodes()
        val shown = mutableSetOf<String>()
        val cut = mutableListOf<String>()
        val sizes = mutableMapOf<String, Float>()
        composeRule.runOnUiThread {
            nodes.forEach { node ->
                val results = mutableListOf<TextLayoutResult>()
                node.config
                    .getOrNull(SemanticsActions.GetTextLayoutResult)
                    ?.action
                    ?.invoke(results)
                val layout = results.single()
                val text = layout.layoutInput.text.text
                // The popup must be what the device's font scale draws, not what an override asked for.
                assertEquals(text, fontScale, layout.layoutInput.density.fontScale)
                shown += text
                sizes[text] = layout.layoutInput.style.fontSize.value
                val ellipsized = (0 until layout.lineCount).any { layout.isLineEllipsized(it) }
                val clippedByParent = node.boundsInRoot.width < node.size.width
                if (layout.hasVisualOverflow || ellipsized || clippedByParent) cut += text
            }
        }
        assertEquals("cut text", emptyList<String>(), cut)
        assertEquals("missing text", emptyList<String>(), expected.filterNot { it in shown })
        // Shrinking further than the row needs cuts nothing, so only a floor sees it.
        assertTrue(
            "text drawn under $smallestTextSp sp: $sizes",
            sizes.values.all { it > smallestTextSp - 0.01f },
        )
    }

    private fun assertLeftToRight(vararg row: String) {
        val lefts =
            row.map {
                composeRule
                    .onNodeWithText(it, useUnmergedTree = true)
                    .fetchSemanticsNode()
                    .boundsInRoot.left
            }
        assertEquals("column order of ${row.toList()}", lefts.sorted(), lefts)
    }

    companion object {
        // The largest font size the watch's display settings offer.
        private const val LARGEST_FONT_SCALE = 1.24f

        private lateinit var previousFontScale: String

        @BeforeClass
        @JvmStatic
        fun rememberFontScale() {
            previousFontScale = shell("settings get system font_scale")
        }

        @AfterClass
        @JvmStatic
        fun restoreFontScale() {
            if (previousFontScale == "null") {
                shell("settings delete system font_scale")
            } else {
                shell("settings put system font_scale $previousFontScale")
            }
            // So the next class does not start under this one's scale. An unset setting reads as 1.
            val previous = previousFontScale.toFloatOrNull() ?: 1f
            check(awaitDeviceFontScale(previous)) { "font scale $previous was not restored" }
        }

        // Written only when it differs: the watch's settings sync can put an earlier value back over one
        // written a few milliseconds after it, as a restore followed by the next test's write would be.
        private fun setDeviceFontScale(fontScale: Float) {
            if (Resources.getSystem().configuration.fontScale == fontScale) return
            shell("settings put system font_scale $fontScale")
            check(awaitDeviceFontScale(fontScale)) { "font scale $fontScale was not applied" }
        }

        private fun awaitDeviceFontScale(fontScale: Float): Boolean {
            val deadline = SystemClock.uptimeMillis() + 15_000L
            while (Resources.getSystem().configuration.fontScale != fontScale) {
                if (SystemClock.uptimeMillis() >= deadline) return false
                SystemClock.sleep(50)
            }
            return true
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
    }
}

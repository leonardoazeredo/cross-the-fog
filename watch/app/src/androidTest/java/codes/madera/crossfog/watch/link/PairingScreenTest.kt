package codes.madera.crossfog.watch.link

import android.content.res.Configuration
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.DeviceConfigurationOverride
import androidx.compose.ui.test.FontScale
import androidx.compose.ui.test.Locales
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.click
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.then
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.intl.LocaleList
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import codes.madera.crossfog.link.Identity
import codes.madera.crossfog.link.PinStore
import codes.madera.crossfog.watch.R
import codes.madera.crossfog.watch.presentation.design.theme.GlanceMapTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.net.Inet4Address
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.sqrt

/** What the pairing screen says and offers in each state. The code itself is in [PairingQrScreenTest]. */
@RunWith(AndroidJUnit4::class)
class PairingScreenTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private var state by mutableStateOf<PairingState>(PairingState.Idle)
    private var language by mutableStateOf("en")
    private var fontScale by mutableStateOf(1f)
    private val called = mutableListOf<String>()
    private val misfits = mutableListOf<String>()

    private fun draw(first: PairingState = PairingState.Idle) {
        state = first
        compose.setContent {
            DeviceConfigurationOverride(
                DeviceConfigurationOverride.Locales(LocaleList(language)) then DeviceConfigurationOverride.FontScale(fontScale),
            ) {
                GlanceMapTheme { PairingContent(state, { called += "done" }, { called += "again" }, { called += "start over" }) }
            }
        }
    }

    private fun text(id: Int): String {
        val configuration = Configuration(context.resources.configuration).apply { setLocale(Locale.forLanguageTag(language)) }
        return context.createConfigurationContext(configuration).getString(id)
    }

    private fun node(id: Int) = compose.onNodeWithText(text(id))

    private fun tap(id: Int) = node(id).performScrollTo().assertIsDisplayed().performClick()

    private fun assertWaits(
        with: PairingState,
        says: Int,
    ) {
        draw(with)
        node(says).assertIsDisplayed()
        compose.onAllNodes(hasClickAction()).assertCountEquals(0)
        assertEquals("the screen may turn off", with != PairingState.Idle, staysOn())
    }

    private fun assertEnds(
        with: PairingState,
        says: Int,
        button: Int,
        calls: String,
    ) {
        draw(with)
        node(says).assertIsDisplayed()
        compose.onAllNodes(hasClickAction()).assertCountEquals(1)
        tap(button)
        assertEquals(listOf(calls), called)
        assertFalse("the screen stays on", staysOn())
    }

    private fun staysOn(): Boolean {
        compose.waitForIdle()
        return compose.activity.window.attributes.run {
            assertEquals(WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE, screenBrightness, 0f)
            flags and WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON != 0
        }
    }

    private val code = PairingCode("a made-up code")

    @Test
    fun idleLooksLikeStarting() = assertWaits(PairingState.Idle, R.string.pairing_connecting)

    @Test
    fun startingWaitsForWifi() = assertWaits(PairingState.Starting, R.string.pairing_connecting)

    @Test
    fun aCodeIsToBeScanned() {
        assertWaits(PairingState.Showing(code), R.string.pairing_scan_with_phone)
        compose.onNodeWithContentDescription(text(R.string.pairing_qr_description)).assertIsDisplayed()
        node(R.string.pairing_scan_again).assertDoesNotExist()
    }

    @Test
    fun aWrongCodeIsToBeScannedAgain() {
        assertWaits(PairingState.Showing(code, PairingNotice.WRONG_CODE), R.string.pairing_wrong_code)
        assertAroundTheCode(R.string.pairing_wrong_code, R.string.pairing_scan_again)
        node(R.string.pairing_scan_with_phone).assertDoesNotExist()
    }

    @Test
    fun aLostConnectionIsToBeScannedAgain() {
        assertWaits(PairingState.Showing(code, PairingNotice.CONNECTION_LOST), R.string.pairing_connection_lost)
        assertAroundTheCode(R.string.pairing_connection_lost, R.string.pairing_scan_again)
        node(R.string.pairing_scan_with_phone).assertDoesNotExist()
    }

    private fun assertAroundTheCode(
        above: Int,
        below: Int,
    ) {
        val picture = compose.onNodeWithContentDescription(text(R.string.pairing_qr_description)).assertIsDisplayed()
        val place = picture.getBoundsInRoot()
        assertTrue("not above", node(above).assertIsDisplayed().getBoundsInRoot().bottom <= place.top)
        assertTrue("not below", node(below).assertIsDisplayed().getBoundsInRoot().top >= place.bottom)
    }

    @Test
    fun pairingWaits() = assertWaits(PairingState.Pairing, R.string.pairing_running)

    @Test
    fun pairedIsDone() = assertEnds(PairingState.Paired, R.string.pairing_paired, R.string.common_done, "done")

    @Test
    fun tooManyTriesNeedANewCode() =
        assertEnds(PairingState.TooManyTries, R.string.pairing_too_many_tries, R.string.pairing_new_qr, "again")

    @Test
    fun anExpiredCodeNeedsANewOne() = assertEnds(PairingState.Expired, R.string.pairing_expired, R.string.pairing_new_qr, "again")

    @Test
    fun noWifiIsRetried() = assertEnds(PairingState.NoWifi, R.string.pairing_no_wifi, R.string.common_retry, "again")

    @Test
    fun anythingElseNeedsANewCode() = assertEnds(PairingState.Failed, R.string.pairing_failed, R.string.pairing_new_qr, "again")

    @Test
    fun aKeyThatFailsOnceNeedsANewCode() {
        assertEnds(PairingState.KeyUnusable(again = false), R.string.pairing_failed, R.string.pairing_new_qr, "again")
        node(R.string.pairing_start_over).assertDoesNotExist()
    }

    @Test
    fun startingOverIsAskedFirst() {
        draw(PairingState.KeyUnusable(again = true))
        node(R.string.pairing_key_unusable).assertIsDisplayed()
        compose.onAllNodes(hasClickAction()).assertCountEquals(1)
        tap(R.string.pairing_start_over)
        node(R.string.pairing_remove_question).assertIsDisplayed()
        node(R.string.pairing_key_unusable).assertDoesNotExist()
        compose.onAllNodes(hasClickAction()).assertCountEquals(2)
        tap(R.string.common_cancel)
        node(R.string.pairing_key_unusable).assertIsDisplayed()
        assertEquals("called before the answer", emptyList<String>(), called)
        tap(R.string.pairing_start_over)
        // Its wait begins only once it is on the screen.
        node(R.string.pairing_remove).performScrollTo().assertIsDisplayed()
        compose.mainClock.advanceTimeBy(500)
        tap(R.string.pairing_remove)
        assertEquals(listOf("start over"), called)
    }

    /** The real screen over a real pairing. Its parts are made up: a key that does not load, and no Wi-Fi. */
    @Test
    fun theButtonsAskThePairingForWhatTheySay() {
        val pins = OnePin()
        val requests = AtomicInteger()
        val pairing =
            WatchPairing(
                pins = { pins },
                identity = LinkIdentity({ true }, { error("broken") }, { error("not asked for") }, { NewKey }),
                requestWifi = { _, _ -> NoWifi.also { requests.incrementAndGet() } },
                phoneReplaced = {},
                clock = ElapsedClock,
                log = {},
            )
        compose.setContent { GlanceMapTheme { PairingScreen(pairing) { called += "done" } } }
        try {
            pairing.open()
            awaitNode(R.string.pairing_failed)
            tap(R.string.pairing_new_qr)
            awaitNode(R.string.pairing_key_unusable)
            assertEquals("removed unasked", 0, pins.removals.get())
            tap(R.string.pairing_start_over)
            node(R.string.pairing_remove).performScrollTo().assertIsDisplayed()
            assertEquals("removed unasked", 0, pins.removals.get())
            compose.mainClock.advanceTimeBy(500)
            tap(R.string.pairing_remove)
            awaitNode(R.string.pairing_no_wifi)
            assertEquals(1, pins.removals.get())
            tap(R.string.common_retry)
            compose.waitUntil("another attempt", WAIT_MS) { requests.get() == 2 }
        } finally {
            pairing.leave()
        }
    }

    private fun awaitNode(id: Int) =
        compose.waitUntil("\"${text(id)}\"", WAIT_MS) { compose.onAllNodesWithText(text(id)).fetchSemanticsNodes().isNotEmpty() }

    private class OnePin : PinStore {
        val removals = AtomicInteger()

        @Volatile private var pin: ByteArray? = ByteArray(32)

        override fun get() = pin

        override fun put(pin: ByteArray) = error("no phone is here")

        override fun clear() {
            pin = null
            removals.incrementAndGet()
        }

        override fun clearIfStale(keyIsGone: () -> Boolean) = keyIsGone().also { check(!it) }
    }

    /** Without Wi-Fi nothing asks for what it holds. */
    private object NewKey : Identity {
        override val chain get() = error("not asked for")
        override val key get() = error("not asked for")
    }

    private object NoWifi : PairingWifi {
        override fun await(): Inet4Address? = null

        override fun cancel() = Unit

        override fun release() = Unit
    }

    /** "Remove" comes up in the place of "Start over". */
    @Test
    fun aSecondQuickTapInTheSamePlaceRemovesNothing() {
        draw(PairingState.KeyUnusable(again = true))
        val startOver = node(R.string.pairing_start_over).performScrollTo()
        val place = startOver.fetchSemanticsNode().boundsInRoot.center
        compose.mainClock.autoAdvance = false

        fun tapThere() {
            compose.onRoot().performTouchInput { click(place) }
            repeat(2) { compose.mainClock.advanceTimeByFrame() }
        }
        tapThere()
        val remove = node(R.string.pairing_remove).assertIsNotEnabled()
        assertTrue("another place", place in remove.fetchSemanticsNode().boundsInRoot)
        tapThere()
        compose.mainClock.advanceTimeBy(350)
        tapThere()
        assertEquals("removed by a quick tap", emptyList<String>(), called)

        // It waits for the first of the two answers only, and again each time it is asked.
        node(R.string.common_cancel).performScrollTo().performClick()
        repeat(2) { compose.mainClock.advanceTimeByFrame() }
        node(R.string.pairing_remove_question).assertDoesNotExist()
        compose.mainClock.advanceTimeBy(1_000)
        tapThere()
        tapThere()
        assertEquals("removed by a quick tap", emptyList<String>(), called)

        compose.mainClock.advanceTimeBy(500)
        remove.assertIsEnabled()
        tapThere()
        assertEquals(listOf("start over"), called)
    }

    /**
     * The texts that scroll, in every language and at the largest font too: each of their lines is whole and can be
     * brought where the round screen is wide enough for it. Each button can be scrolled to; whether the round screen
     * shows all of it is not looked at.
     */
    @Test
    fun longTextsCanBeReadToTheirEnd() {
        draw()
        for (tag in listOf("en", "de", "es", "fr", "it", "pl")) {
            for (scale in listOf(1f, 1.6f)) {
                language = tag
                fontScale = scale
                for ((ended, says, buttons) in ENDED) {
                    // Through another state, so that a question left open is gone.
                    state = PairingState.Starting
                    compose.waitForIdle()
                    state = ended
                    if (says == R.string.pairing_remove_question) tap(R.string.pairing_start_over)
                    compose.waitForIdle()
                    val where = "$tag at $scale: \"${text(says)}\""
                    for (button in buttons) node(button).performScrollTo().assertIsDisplayed()
                    measure(says, where)
                }
                for ((waits, says) in WAITING) {
                    state = waits
                    measure(says, "$tag at $scale: \"${text(says)}\"")
                }
            }
        }
        assertEquals(emptyList<String>(), misfits)
    }

    private fun measure(
        id: Int,
        where: String,
    ) {
        val node = node(id).fetchSemanticsNode()
        val layout =
            mutableListOf<TextLayoutResult>()
                .also {
                    node.config[SemanticsActions.GetTextLayoutResult]
                        .action
                        ?.invoke(it)
                }.single()
        if (layout.hasVisualOverflow) misfits += "cut off: $where"
        val screen = compose.onRoot().fetchSemanticsNode()
        val radius = screen.size.width / 2f
        val range =
            compose
                .onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.VerticalScrollAxisRange))
                .fetchSemanticsNodes()
                .singleOrNull()
                ?.config
                ?.getOrNull(SemanticsProperties.VerticalScrollAxisRange)
        val scrolled = range?.value?.invoke() ?: 0f
        val more = range?.maxValue?.invoke() ?: 0f
        val origin: Offset = node.positionInRoot
        for (line in 0 until layout.lineCount) {
            val half = max(abs(origin.x + layout.getLineLeft(line) - radius), abs(origin.x + layout.getLineRight(line) - radius))
            val room = sqrt(max(0f, radius * radius - half * half))
            // Where the line can be, from all the way down to all the way up.
            val lowest = origin.y + scrolled + layout.getLineTop(line) - radius
            val highest = lowest - more
            val height = layout.getLineBottom(line) - layout.getLineTop(line)
            if (highest > room - height || lowest < -room) misfits += "line $line is never inside the circle: $where"
        }
    }

    private companion object {
        const val WAIT_MS = 60_000L
        val WAITING =
            listOf(
                PairingState.Starting to R.string.pairing_connecting,
                PairingState.Pairing to R.string.pairing_running,
            )
        val ENDED =
            listOf(
                Triple(PairingState.Paired, R.string.pairing_paired, listOf(R.string.common_done)),
                Triple(PairingState.TooManyTries, R.string.pairing_too_many_tries, listOf(R.string.pairing_new_qr)),
                Triple(PairingState.Expired, R.string.pairing_expired, listOf(R.string.pairing_new_qr)),
                Triple(PairingState.NoWifi, R.string.pairing_no_wifi, listOf(R.string.common_retry)),
                Triple(PairingState.Failed, R.string.pairing_failed, listOf(R.string.pairing_new_qr)),
                Triple(PairingState.KeyUnusable(again = true), R.string.pairing_key_unusable, listOf(R.string.pairing_start_over)),
                Triple(
                    PairingState.KeyUnusable(again = true),
                    R.string.pairing_remove_question,
                    listOf(R.string.pairing_remove, R.string.common_cancel),
                ),
            )
    }
}

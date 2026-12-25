package codes.madera.crossfog.watch.link

import android.Manifest
import android.app.UiAutomation
import android.content.Context
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import android.os.SystemClock
import android.view.KeyEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import codes.madera.crossfog.link.CloseInfo
import codes.madera.crossfog.link.CloseReason
import codes.madera.crossfog.link.LinkConfig
import codes.madera.crossfog.link.PinStore
import codes.madera.crossfog.link.Sessions
import codes.madera.crossfog.watch.AppContainer
import codes.madera.crossfog.watch.GlanceMapWearApp
import codes.madera.crossfog.watch.R
import codes.madera.crossfog.watch.presentation.MainActivity
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.net.Inet4Address
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * When the pairing begins and ends in the real app: the real activity with its own navigation and ambient mode, driven
 * by taps, swipes and keys as a user does. Only the parts under [WatchPairing] are not the real ones: it listens on
 * 127.0.0.1, and its phone says nothing. No assertion prints a code, an address or a port.
 */
@RunWith(AndroidJUnit4::class)
class PairingInTheAppTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val automation: UiAutomation = instrumentation.uiAutomation
    private val context: Context = instrumentation.targetContext
    private val container = (context.applicationContext as GlanceMapWearApp).container
    private val delegate = AppContainer::class.java.getDeclaredField("watchPairing\$delegate").apply { isAccessible = true }
    private val realPairing = delegate.get(container)
    private val alias = "crossfog.link.test.screen"
    private val settings = container.settingsRepository
    private val asksForMaps = runBlocking { !settings.missingMapPromptDisabled.first() }

    private val requests = CopyOnWriteArrayList<FakeWifi>()
    private val servers = CopyOnWriteArrayList<ServerSocket>()
    private val phones = CopyOnWriteArrayList<Socket>()

    @Volatile private var wifi = Wifi.THERE

    @Volatile private var phonePairs = false

    @Volatile private var onStore: (ByteArray) -> Unit = {}
    private lateinit var scenario: ActivityScenario<MainActivity>

    private enum class Wifi { THERE, NONE, NOT_YET }

    private inner class FakeWifi : PairingWifi {
        val cancelled = CountDownLatch(1)
        val released = CountDownLatch(1)

        override fun await(): Inet4Address? =
            when (wifi) {
                Wifi.THERE -> InetAddress.getByName("127.0.0.1") as Inet4Address
                Wifi.NONE -> null
                Wifi.NOT_YET -> null.also { cancelled.await() }
            }

        override fun cancel() = cancelled.countDown()

        override fun release() = released.countDown()
    }

    private val noPin =
        object : PinStore {
            override fun get(): ByteArray? = null

            override fun put(pin: ByteArray) = onStore(pin)

            override fun clear() = Unit

            override fun clearIfStale(keyIsGone: () -> Boolean) = false
        }

    private val pairing =
        WatchPairing(
            pins = { noPin },
            identity = keystoreIdentity(alias),
            requestWifi = { _, _ -> FakeWifi().also { requests += it } },
            phoneReplaced = {},
            clock = ElapsedClock,
            log = {},
            // The silent phone is waited for until the pairing is left, and no longer.
            config = LinkConfig(ENDLESS, ENDLESS, ENDLESS, silenceTimeoutMs = ENDLESS, closeTimeoutMs = 1),
            listen = { address -> ServerSocket(0, 4, address).also { servers += it } },
            newSession = { raw, identity, offer, pins, clock, config, events ->
                events.ready()
                if (phonePairs) {
                    pins.put(ByteArray(32))
                    events.closedWith(CloseInfo(CloseReason.PAIRING_COMPLETE, null, null))
                }
                Sessions.pairingWatch(raw, identity, offer, pins, clock, config, events)
            },
        )

    @Before
    fun openTheSettings() {
        for (permission in listOf(Manifest.permission.ACCESS_COARSE_LOCATION, Manifest.permission.ACCESS_FINE_LOCATION)) {
            automation.grantRuntimePermission(context.packageName, permission)
        }
        press(KeyEvent.KEYCODE_WAKEUP)
        // It covers the map's menu as soon as the watch knows where it is.
        runBlocking { settings.setMissingMapPromptDisabled(true) }
        delegate.set(container, lazyOf(pairing))
        scenario = ActivityScenario.launch(MainActivity::class.java)
        open(R.string.common_settings, R.string.navigate_menu)
        open(R.string.settings_general, R.string.common_settings)
        var ways = AccessibilityNodeInfo.ACTION_SCROLL_FORWARD to AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
        eventually("Link chip") {
            node(R.string.settings_link) != null || false.also { if (!scroll(ways.first)) ways = ways.second to ways.first }
        }
    }

    @After
    fun cleanUp() {
        press(KeyEvent.KEYCODE_WAKEUP)
        phones.forEach { it.close() }
        if (::scenario.isInitialized) scenario.close()
        pairing.leave()
        delegate.set(container, realPairing)
        runBlocking { settings.setMissingMapPromptDisabled(!asksForMaps) }
        WatchKeystoreIdentity.delete(alias)
    }

    // The user's hands.

    private fun shell(command: String) =
        ParcelFileDescriptor.AutoCloseInputStream(automation.executeShellCommand(command)).use { it.readBytes() }

    private fun press(key: Int) {
        shell("input keyevent $key")
    }

    private fun swipeAway(
        from: Int,
        to: Int,
    ) {
        val middle = context.resources.displayMetrics.widthPixels / 2
        again("end by a swipe", { shell("input swipe $from $middle $to $middle 250") }) { pairing.state.value == PairingState.Idle }
    }

    private fun swipeBack() = swipeAway(5, context.resources.displayMetrics.widthPixels - 40)

    private fun swipeToTheMap() = swipeAway(context.resources.displayMetrics.widthPixels - 5, 40)

    /** Not by a swipe, which a slow machine turns into a tap on what is under it. False at the list's end. */
    private fun scroll(action: Int): Boolean {
        val list = find(automation.rootInActiveWindow) { it.isScrollable && action in it.actionList.map { offer -> offer.id } }
        return list?.performAction(action) ?: false
    }

    private fun node(id: Int): AccessibilityNodeInfo? {
        val wanted = context.getString(id)
        return find(automation.rootInActiveWindow) { it.text?.toString() == wanted || it.contentDescription?.toString() == wanted }
    }

    private fun find(
        node: AccessibilityNodeInfo?,
        wanted: (AccessibilityNodeInfo) -> Boolean,
    ): AccessibilityNodeInfo? =
        when {
            node == null || wanted(node) -> node
            else -> (0 until node.childCount).firstNotNullOfOrNull { find(node.getChild(it), wanted) }
        }

    private fun awaitNode(id: Int) = eventually("\"${context.getString(id)}\" on the screen") { node(id) != null }

    /** By the button itself and not by its place, which may still be moving. */
    private fun tap(
        id: Int,
        times: Int = 1,
    ) = eventually("\"${context.getString(id)}\" to tap") { click(id, times) }

    private fun click(
        id: Int,
        times: Int = 1,
    ): Boolean {
        val button = generateSequence(node(id)) { it.parent }.firstOrNull { it.isClickable }
        // Only the first has to find it there.
        return (1..times).map { button?.performAction(AccessibilityNodeInfo.ACTION_CLICK) ?: false }.first()
    }

    private fun open(
        id: Int,
        by: Int,
    ) = again("\"${context.getString(id)}\" on the screen", { click(by) }) { node(id) != null }

    /** A slow machine drops a tap or a swipe. One that follows too soon would stop what the last has set moving. */
    private fun again(
        what: String,
        act: () -> Unit,
        condition: () -> Boolean,
    ) {
        var next = 0L
        eventually(what) {
            condition() ||
                false.also {
                    if (SystemClock.elapsedRealtime() >= next) {
                        act()
                        next = SystemClock.elapsedRealtime() + AGAIN_MS
                    }
                }
        }
    }

    private fun eventually(
        what: String,
        condition: () -> Boolean,
    ) {
        val end = SystemClock.elapsedRealtime() + WAIT_MS
        while (!condition()) {
            assertTrue("no $what", SystemClock.elapsedRealtime() < end)
            SystemClock.sleep(50)
        }
    }

    /** Asked of the system first: the code is also gone from the screen when the pairing has ended. */
    private fun fallAsleep() {
        press(KeyEvent.KEYCODE_SLEEP)
        eventually("sleep") { !context.getSystemService(PowerManager::class.java).isInteractive }
        eventually("ambient mode") { node(R.string.pairing_qr_description) == null }
    }

    // What the pairing does.

    private fun openToCode(): PairingCode {
        open(R.string.pairing_qr_description, R.string.settings_link)
        return shown()
    }

    private fun shown() = (pairing.state.value as PairingState.Showing).code

    /** Dials as a phone would: the watch is listening if this gets through to a session. */
    private fun dial() {
        phones += Socket(InetAddress.getByName("127.0.0.1"), servers.last().localPort)
    }

    private fun assertRunsOn(code: PairingCode) {
        assertSame("another code", code, shown())
        assertEquals("attempts", 1, requests.size)
        assertFalse("the listener was closed", servers.single().isClosed)
        assertEquals("Wi-Fi was given back", 1L, requests.single().released.count)
    }

    private fun assertGaveEverythingBack() {
        eventually("end of every attempt") { requests.all { it.released.count == 0L } }
        assertTrue("a listener is left", servers.all { it.isClosed })
    }

    private fun assertLeftForTheSettings() {
        awaitNode(R.string.settings_link)
        eventually("end of the pairing") { pairing.state.value == PairingState.Idle }
        assertGaveEverythingBack()
        assertEquals("attempts", 1, requests.size)
    }

    @Test
    fun ambientAndBackShowsTheSameCodeWithItsListenerAlive() {
        val code = openToCode()
        fallAsleep()
        assertRunsOn(code)
        press(KeyEvent.KEYCODE_WAKEUP)
        awaitNode(R.string.pairing_qr_description)
        assertRunsOn(code)
        dial()
        awaitNode(R.string.pairing_running)
    }

    @Test
    fun aSwipeBackLeavesWhileItWaitsForWifi() {
        wifi = Wifi.NOT_YET
        open(R.string.pairing_connecting, R.string.settings_link)
        assertEquals(PairingState.Starting, pairing.state.value)
        swipeBack()
        assertLeftForTheSettings()
    }

    /** One step back has to be enough. By the key, as a swipe may be repeated and would hide a second screen. */
    @Test
    fun twoTapsOpenItOnce() {
        wifi = Wifi.NOT_YET
        tap(R.string.settings_link, times = 2)
        awaitNode(R.string.pairing_connecting)
        press(KeyEvent.KEYCODE_BACK)
        assertLeftForTheSettings()
    }

    @Test
    fun aSwipeBackLeavesWhileTheCodeIsShown() {
        openToCode()
        swipeBack()
        assertLeftForTheSettings()
    }

    @Test
    fun aSwipeBackLeavesWhileAPhonePairs() {
        openToCode()
        dial()
        awaitNode(R.string.pairing_running)
        swipeBack()
        assertLeftForTheSettings()
    }

    @Test
    fun aSwipeToTheMapLeavesToo() {
        openToCode()
        swipeToTheMap()
        awaitNode(R.string.navigate_menu)
        assertEquals(PairingState.Idle, pairing.state.value)
        assertGaveEverythingBack()
    }

    @Test
    fun doneGoesBackToTheSettings() {
        phonePairs = true
        openToCode()
        dial()
        awaitNode(R.string.pairing_paired)
        // The phone hangs up once it has the last message.
        phones.single().close()
        tap(R.string.common_done, times = 2)
        // Leaving ends in the state that a screen shown anew begins with, which this one must not show on its way out.
        eventually("Link chip") {
            assertTrue("it seems to begin again", node(R.string.pairing_connecting) == null)
            node(R.string.settings_link) != null && node(R.string.pairing_paired) == null
        }
        assertLeftForTheSettings()
    }

    /** The row over what is really stored, with the settings on the screen all the while. */
    @Test
    fun theRowSaysPairedOnceAPairingThatWasLeftHasStoredItsPhone() {
        val pins = container.watchLink.pins
        assumeTrue("this watch is paired", pins.get() == null && !WatchKeystoreIdentity.exists())
        awaitNode(R.string.settings_link_not_paired)
        val asked = CountDownLatch(1)
        val goOn = CountDownLatch(1)
        onStore = {
            asked.countDown()
            check(goOn.await(WAIT_MS, TimeUnit.MILLISECONDS))
            pins.put(it)
        }
        phonePairs = true
        try {
            WatchKeystoreIdentity.loadOrCreate()
            openToCode()
            dial()
            assertTrue("no store was asked", asked.await(WAIT_MS, TimeUnit.MILLISECONDS))
            swipeBack()
            awaitNode(R.string.settings_link_not_paired)
            assertEquals(PairingState.Idle, pairing.state.value)
            goOn.countDown()
            awaitNode(R.string.settings_link_paired)
        } finally {
            // What is stored here is the real app's, and would make every later run skip this test.
            pairing.leave()
            goOn.countDown()
            try {
                eventually("end of the pairing") { pairing.attemptsOver.value >= requests.size }
            } finally {
                try {
                    pins.clear()
                } finally {
                    WatchKeystoreIdentity.delete()
                }
            }
        }
    }

    @Test
    fun aNewActivityGoesOnWithTheSameCode() {
        val code = openToCode()
        lateinit var first: MainActivity
        scenario.onActivity { first = it }
        scenario.recreate()
        scenario.onActivity { assertNotSame(first, it) }
        awaitNode(R.string.pairing_qr_description)
        assertRunsOn(code)
    }

    @Test
    fun theWatchFaceEndsItAndComingBackShowsANewCode() {
        val code = openToCode()
        leaveTheApp()
        eventually("end of the pairing") { pairing.state.value == PairingState.Idle }
        assertGaveEverythingBack()
        assertEquals("attempts", 1, requests.size)
        comeBack()
        awaitNode(R.string.pairing_qr_description)
        assertNotSame("the same code", code, shown())
        assertEquals("attempts", 2, requests.size)
        assertFalse("the listener was closed", servers.last().isClosed)
    }

    /** Ambient mode has taken the screen away by then, so only what stands above it can hear of this. */
    @Test
    fun theWatchFaceEndsItOutOfAmbientModeToo() {
        val code = openToCode()
        fallAsleep()
        assertRunsOn(code)
        leaveTheApp()
        eventually("end of the pairing") { pairing.state.value == PairingState.Idle }
        assertGaveEverythingBack()
        press(KeyEvent.KEYCODE_WAKEUP)
        comeBack()
        awaitNode(R.string.pairing_qr_description)
        assertEquals("attempts", 2, requests.size)
    }

    @Test
    fun howItEndedIsStillThereAfterTheWatchFace() {
        wifi = Wifi.NONE
        open(R.string.pairing_no_wifi, R.string.settings_link)
        leaveTheApp()
        eventually("other screen") { node(R.string.pairing_no_wifi) == null }
        comeBack()
        awaitNode(R.string.pairing_no_wifi)
        assertEquals(PairingState.NoWifi, pairing.state.value)
        assertEquals("attempts", 1, requests.size)
    }

    @Test
    fun anActivityThatIsFinishedLeavesItWhereverItWas() {
        wifi = Wifi.NONE
        open(R.string.pairing_no_wifi, R.string.settings_link)
        scenario.onActivity { it.finish() }
        eventually("end of the pairing") { pairing.state.value == PairingState.Idle }
        assertGaveEverythingBack()
    }

    /**
     * Stops the activity as the watch face does, with another activity in front. Not by the home key, as the emulator is
     * always charging and shows a screen of its own there, which can then lie over the app.
     */
    private fun leaveTheApp() {
        scenario.moveToState(Lifecycle.State.CREATED)
    }

    private fun comeBack() {
        scenario.moveToState(Lifecycle.State.RESUMED)
    }
}

private const val WAIT_MS = 120_000L
private const val AGAIN_MS = 5_000L
private const val ENDLESS = 3_600_000L

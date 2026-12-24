package codes.madera.crossfog.watch.link

import android.Manifest
import android.app.UiAutomation
import android.content.Context
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import android.os.SystemClock
import android.view.KeyEvent
import android.view.accessibility.AccessibilityNodeInfo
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
            identity =
                LinkIdentity(
                    isPresent = { WatchKeystoreIdentity.exists(alias) },
                    load = { WatchKeystoreIdentity.load(alias) },
                    make = { WatchKeystoreIdentity.loadOrCreate(alias) },
                    replace = { WatchKeystoreIdentity.replace(alias) },
                ),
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
        delegate.set(container, lazyOf(pairing))
        scenario = ActivityScenario.launch(MainActivity::class.java)
        tap(R.string.navigate_menu)
        tap(R.string.common_settings)
        awaitNode(R.string.settings_general)
        eventually("Link chip") { node(R.string.settings_link) != null || false.also { swipe(300, 100, horizontal = false) } }
    }

    @After
    fun cleanUp() {
        press(KeyEvent.KEYCODE_WAKEUP)
        phones.forEach { it.close() }
        if (::scenario.isInitialized) scenario.close()
        pairing.leave()
        delegate.set(container, realPairing)
        WatchKeystoreIdentity.delete(alias)
    }

    // The user's hands.

    private fun shell(command: String) =
        ParcelFileDescriptor.AutoCloseInputStream(automation.executeShellCommand(command)).use { it.readBytes() }

    private fun press(key: Int) {
        shell("input keyevent $key")
    }

    private fun swipe(
        from: Int,
        to: Int,
        horizontal: Boolean = true,
    ) {
        val middle = context.resources.displayMetrics.widthPixels / 2
        shell(if (horizontal) "input swipe $from $middle $to $middle 250" else "input swipe $middle $from $middle $to 250")
    }

    private fun swipeBack() = swipe(5, context.resources.displayMetrics.widthPixels - 40)

    private fun node(id: Int): AccessibilityNodeInfo? {
        val wanted = context.getString(id)

        fun find(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? =
            when {
                node == null -> null
                node.text?.toString() == wanted || node.contentDescription?.toString() == wanted -> node
                else -> (0 until node.childCount).firstNotNullOfOrNull { find(node.getChild(it)) }
            }
        return find(automation.rootInActiveWindow)
    }

    private fun awaitNode(id: Int) = eventually("\"${context.getString(id)}\" on the screen") { node(id) != null }

    /** By the button itself and not by its place, which may still be moving. */
    private fun tap(
        id: Int,
        times: Int = 1,
    ) = eventually("\"${context.getString(id)}\" to tap") {
        val button = generateSequence(node(id)) { it.parent }.firstOrNull { it.isClickable }
        // Only the first has to find it there.
        (1..times).map { button?.performAction(AccessibilityNodeInfo.ACTION_CLICK) ?: false }.first()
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

    // What the pairing does.

    private fun openToCode(): PairingCode {
        tap(R.string.settings_link)
        awaitNode(R.string.pairing_qr_description)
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
        press(KeyEvent.KEYCODE_SLEEP)
        eventually("ambient mode") { node(R.string.pairing_qr_description) == null }
        assertFalse(context.getSystemService(PowerManager::class.java).isInteractive)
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
        tap(R.string.settings_link, times = 2)
        awaitNode(R.string.pairing_connecting)
        assertEquals(PairingState.Starting, pairing.state.value)
        swipeBack()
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
        val width = context.resources.displayMetrics.widthPixels
        swipe(width - 5, 40)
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
            goOn.await()
            pins.put(it)
        }
        phonePairs = true
        try {
            WatchKeystoreIdentity.loadOrCreate()
            openToCode()
            dial()
            asked.await()
            swipeBack()
            awaitNode(R.string.settings_link_not_paired)
            assertEquals(PairingState.Idle, pairing.state.value)
            goOn.countDown()
            awaitNode(R.string.settings_link_paired)
        } finally {
            goOn.countDown()
            eventually("end of the pairing") { pairing.attemptsOver.value == requests.size }
            pins.clear()
            WatchKeystoreIdentity.delete()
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
        press(KeyEvent.KEYCODE_HOME)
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
        openToCode()
        press(KeyEvent.KEYCODE_SLEEP)
        eventually("ambient mode") { node(R.string.pairing_qr_description) == null }
        shell("am start -W -a android.intent.action.MAIN -c android.intent.category.HOME")
        eventually("end of the pairing") { pairing.state.value == PairingState.Idle }
        assertGaveEverythingBack()
    }

    @Test
    fun howItEndedIsStillThereAfterTheWatchFace() {
        wifi = Wifi.NONE
        tap(R.string.settings_link)
        awaitNode(R.string.pairing_no_wifi)
        press(KeyEvent.KEYCODE_HOME)
        eventually("watch face") { node(R.string.pairing_no_wifi) == null }
        comeBack()
        awaitNode(R.string.pairing_no_wifi)
        assertEquals(PairingState.NoWifi, pairing.state.value)
        assertEquals("attempts", 1, requests.size)
    }

    @Test
    fun anActivityThatIsFinishedLeavesItWhereverItWas() {
        wifi = Wifi.NONE
        tap(R.string.settings_link)
        awaitNode(R.string.pairing_no_wifi)
        scenario.onActivity { it.finish() }
        eventually("end of the pairing") { pairing.state.value == PairingState.Idle }
        assertGaveEverythingBack()
    }

    /** As the launcher does it. */
    private fun comeBack() {
        val launch = "am start -W -a android.intent.action.MAIN -c android.intent.category.LAUNCHER"
        shell("$launch -n ${context.packageName}/${MainActivity::class.java.name}")
    }
}

private const val WAIT_MS = 30_000L
private const val ENDLESS = 3_600_000L

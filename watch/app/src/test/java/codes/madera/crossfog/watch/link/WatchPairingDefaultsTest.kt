package codes.madera.crossfog.watch.link

import codes.madera.crossfog.link.LinkConfig
import codes.madera.crossfog.link.Sessions
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.Inet4Address
import java.net.ServerSocket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch

/** What the app gets, which passes only the parts a test cannot do without. No rig, as that brings its own. */
class WatchPairingDefaultsTest {
    private val strangers = mutableListOf<LoopbackSocket>()
    private val given = CountDownLatch(1)
    private val pins = MemoryPins()

    /** Stands still: the app's limits are short enough for a loaded machine to miss. */
    private val clock = ManualClock()
    private val identity = LinkIdentity({ true }, { HandOffKeys.watch }, { error("not here") }, { error("not here") })

    private val wifi =
        object : PairingWifi {
            override fun await() = LOOPBACK as Inet4Address

            override fun cancel() = Unit

            override fun release() = given.countDown()
        }

    private var pairing = WatchPairing({ pins }, identity, { _, _ -> wifi }, {}, clock, {})

    @After
    fun after() {
        pairing.leave()
        strangers.forEach { it.close() }
        awaitThreadsEnd()
    }

    private fun attemptThreads() = Thread.getAllStackTraces().keys.filter { it.name == "link-pairing" }

    private fun awaitThreadsEnd() = eventually("its thread's end") { attemptThreads().isEmpty() }

    private fun openToCode(): PairingCode {
        pairing.open()
        eventually("a code") { pairing.state.value is PairingState.Showing }
        return (pairing.state.value as PairingState.Showing).code
    }

    /** The phone reads the address out of the code, and refuses any other than the one the watch was given. */
    @Test
    fun itPairsOverTheAddressItWasGiven() {
        val code = openToCode()
        assertTrue("it can keep a process alive", attemptThreads().single().isDaemon)
        PairingPhone(code.scanned()).assertPairs()
        eventually("the pairing") { pairing.state.value == PairingState.Paired }
        given.within("the release of Wi-Fi")
    }

    @Test
    fun aHostThatSaysNothingIsGoneBeforeThePhoneBehindItGivesUp() {
        val limits = WatchPairing.LIMITS
        assertEquals(LinkConfig(3_000, 5_000, 4_000, closeTimeoutMs = 5_000), limits)
        assertTrue(limits.handshakeTimeoutMs + limits.helloTimeoutMs < LinkConfig().handshakeTimeoutMs)
    }

    /** How long Wi-Fi may stay on for nobody, and how many may wait behind one that says nothing. */
    @Test
    fun aLeaveIsSeenWithinASecondAndFourHostsCanWait() {
        lateinit var server: ServerSocket
        pairing =
            WatchPairing({ pins }, identity, { _, _ -> wifi }, {}, clock, {}, listen = { address ->
                ServerSocket(0, 1, address).also { server = it }
            })
        openToCode()
        assertTrue("it waits longer, or for ever", server.soTimeout in 1..1_000)
        assertEquals(4, WatchPairing.BACKLOG)
    }

    @Test
    fun aSessionGetsThoseLimits() {
        val seen = CopyOnWriteArrayList<LinkConfig>()
        pairing =
            WatchPairing(
                { pins },
                identity,
                { _, _ -> wifi },
                {},
                clock,
                {},
                newSession = { raw, identity, offer, pins, clock, config, events ->
                    seen += config
                    Sessions.pairingWatch(raw, identity, offer, pins, clock, config, events)
                },
            )
        PairingPhone(openToCode().scanned()).assertPairs()
        assertEquals(listOf(WatchPairing.LIMITS), seen.toList())
    }

    /** With nobody connected only the end of its own wait lets the thread see it. */
    @Test
    fun aLeaveIsSeenWithNobodyConnected() {
        openToCode()
        pairing.leave()
        given.within("the release of Wi-Fi")
        awaitThreadsEnd()
    }

    /** One the system has no room for is not kept waiting but turned away. */
    @Test
    fun aPhoneFindsRoomBehindThreeHostsThatSayNothing() {
        val address = openToCode().scanned().address()
        repeat(4) { LoopbackSocket().also(strangers::add).connect(address, 5_000) }
    }
}

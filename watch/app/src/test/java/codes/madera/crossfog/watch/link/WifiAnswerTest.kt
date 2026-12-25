package codes.madera.crossfog.watch.link

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/** What one request for Wi-Fi comes to, as Android tells it. The addresses are from the ranges for documentation. */
class WifiAnswerTest {
    private val losses = AtomicInteger()

    /** An hour, so that no wait ends by itself within the time a test gives it. */
    private val answer = WifiAnswer<String>(3_600_000) { losses.incrementAndGet() }

    private fun ip(text: String): InetAddress = InetAddress.getByName(text)

    private val own = ip("192.0.2.7")
    private val other = ip("192.0.2.8")

    /** Waits on a thread of its own, and is there once it does. */
    private inner class Waiter(
        private val on: WifiAnswer<String> = answer,
    ) {
        private val got = arrayOf<Any?>("nothing yet")
        private val thread = thread(isDaemon = true) { got[0] = on.await()?.let { it.network to it.address } }

        fun awaitWaiting() = apply { eventually("the wait") { thread.state == Thread.State.TIMED_WAITING } }

        fun assertGets(what: Pair<String, InetAddress>?) {
            thread.join(20_000)
            assertFalse("the wait goes on", thread.isAlive)
            assertEquals(what, got[0])
        }
    }

    private fun given() {
        answer.addressesAre("home", listOf(own))
        assertEquals(own, answer.await()?.address)
    }

    @Test
    fun theFirstIpv4AddressAnotherDeviceCanReachIsTaken() {
        val none = listOf("127.0.0.1", "169.254.3.4", "0.0.0.0", "2001:db8::7", "fe80::7").map(::ip)
        assertNull(ownAddress(none))
        assertNull(ownAddress(emptyList()))
        assertEquals(own, ownAddress(none + own + other))
    }

    @Test
    fun aNetworkWithNoSuchAddressIsWaitedOnUntilItHasOne() {
        answer.addressesAre("home", listOf(ip("fe80::7")))
        val waiter = Waiter().awaitWaiting()
        answer.addressesAre("home", listOf(ip("fe80::7"), own))
        waiter.assertGets("home" to own)
        assertEquals("nothing was given before", 0, losses.get())
    }

    /** Android's own limit ends when the network is there, with an address or not. */
    @Test
    fun theWaitForAnAddressHasALimitToo() {
        val short = WifiAnswer<String>(30) { losses.incrementAndGet() }
        short.addressesAre("home", emptyList())
        Waiter(short).assertGets(null)
    }

    /** It is waited for again, and the wait gets the next one. */
    @Test
    fun aNetworkThatIsGoneBeforeTheWaitIsNotGiven() {
        answer.addressesAre("home", listOf(own))
        answer.lost("home")
        val waiter = Waiter().awaitWaiting()
        answer.addressesAre("work", listOf(other))
        waiter.assertGets("work" to other)
        assertEquals("nothing was given before", 0, losses.get())
    }

    /** As when Android found none, too: it says so by a cancel. */
    @Test
    fun aCancelEndsTheWaitAndOneThatBeginsLater() {
        val waiter = Waiter().awaitWaiting()
        answer.cancel()
        waiter.assertGets(null)
        answer.addressesAre("home", listOf(own))
        Waiter().assertGets(null)
    }

    private fun assertLostOnce(change: () -> Unit) {
        given()
        change()
        assertEquals(1, losses.get())
        change()
        answer.addressesAre("home", listOf(own))
        answer.lost("home")
        assertEquals("told once", 1, losses.get())
    }

    @Test
    fun aLostNetworkIsTold() = assertLostOnce { answer.lost("home") }

    @Test
    fun anotherAddressIsTold() = assertLostOnce { answer.addressesAre("home", listOf(other)) }

    @Test
    fun anAddressThatIsGoneIsTold() = assertLostOnce { answer.addressesAre("home", listOf(ip("fe80::7"))) }

    @Test
    fun anotherNetworkWithTheSameAddressIsTold() = assertLostOnce { answer.addressesAre("work", listOf(own)) }

    @Test
    fun theSameAddressAgainAndAnotherNetworksEndAreNoNews() {
        given()
        answer.addressesAre("home", listOf(ip("fe80::7"), own))
        answer.lost("work")
        assertEquals(0, losses.get())
    }

    @Test
    fun nothingIsToldAfterACancel() {
        given()
        answer.cancel()
        answer.lost("home")
        assertEquals(0, losses.get())
    }

    /** Who hears of it may come back with a release. */
    @Test
    fun itIsToldWithNoLockHeld() {
        val changes = listOf<WifiAnswer<String>.() -> Unit>({ lost("home") }, { addressesAre("home", listOf(own)) })
        for (change in changes) {
            lateinit var asked: WifiAnswer<String>
            asked =
                WifiAnswer(20_000) {
                    val back = thread { asked.cancel() }
                    back.join(20_000)
                    assertTrue("the lock is held", !back.isAlive)
                    losses.incrementAndGet()
                }
            asked.addressesAre("home", listOf(other))
            asked.await()
            asked.change()
        }
        assertEquals(2, losses.get())
    }
}

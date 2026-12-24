package codes.madera.crossfog.watch.link

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/** What one request for Wi-Fi comes to, as Android tells it. The addresses are from the ranges for documentation. */
class WifiAnswerTest {
    private val losses = AtomicInteger()
    private val answer = WifiAnswer<String>(20_000) { losses.incrementAndGet() }

    private fun ip(text: String): InetAddress = InetAddress.getByName(text)

    private val own = ip("192.0.2.7")
    private val other = ip("192.0.2.8")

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
    fun aNetworkWithNoSuchAddressIsWaitedOn() {
        answer.addressesAre("home", listOf(ip("fe80::7")))
        val waiting = CountDownLatch(1)
        val later =
            thread {
                waiting.within("the wait")
                answer.addressesAre("home", listOf(ip("fe80::7"), own))
            }
        waiting.countDown()
        val got = answer.await()!!
        assertEquals("home" to own, got.network to got.address)
        later.join()
        assertEquals("nothing was given before", 0, losses.get())
    }

    /** Android's own limit ends when the network is there, with an address or not. */
    @Test
    fun theWaitForAnAddressHasALimitToo() {
        val short = WifiAnswer<String>(30) { losses.incrementAndGet() }
        short.addressesAre("home", emptyList())
        val got = arrayOf<Any?>("nothing yet")
        thread(isDaemon = true) { got[0] = short.await() }.join(20_000)
        assertNull("the wait goes on", got[0])
    }

    @Test
    fun aNetworkThatIsGoneBeforeTheWaitIsNotGiven() {
        answer.addressesAre("home", listOf(own))
        answer.lost("home")
        answer.cancel()
        assertNull(answer.await())
        assertEquals(0, losses.get())
    }

    /** As when Android found none, too: it says so by a cancel. */
    @Test
    fun aCancelEndsTheWaitAndOneThatBeginsLater() {
        val got = arrayOf<Any?>("nothing yet")
        val waiter = thread(isDaemon = true) { got[0] = answer.await() }
        eventually("the wait") { waiter.state == Thread.State.TIMED_WAITING }
        answer.cancel()
        waiter.join(20_000)
        assertNull(got[0])
        answer.addressesAre("home", listOf(own))
        assertNull("one that comes later is nobody's", answer.await())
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
        lateinit var own: WifiAnswer<String>
        own =
            WifiAnswer(20_000) {
                val back = thread { own.cancel() }
                back.join(20_000)
                assertTrue("the lock is held", !back.isAlive)
                losses.incrementAndGet()
            }
        own.addressesAre("home", listOf(other))
        own.await()
        own.lost("home")
        assertEquals(1, losses.get())
    }
}

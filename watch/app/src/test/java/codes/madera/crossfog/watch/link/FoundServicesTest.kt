package codes.madera.crossfog.watch.link

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** One run of discovery, as Android tells it. The addresses are from the ranges for documentation. */
class FoundServicesTest {
    /** Android's end of one look-up. */
    private inner class Asked(
        val service: String,
        val answer: (List<InetAddress>?, Int) -> Unit,
    ) {
        @Volatile var ends = 0

        fun end() {
            underLock = underLock || isHeld()
            ends++
            onEnd()
        }
    }

    private val asked = CopyOnWriteArrayList<Asked>()
    private val logged = CopyOnWriteArrayList<String>()

    /** Before Android returns from being asked. */
    private var onAsk: (Asked) -> Unit = {}
    private var onEnd: () -> Unit = {}
    private var underLock = false

    private val services: FoundServices<String> =
        FoundServices(
            { service, answer ->
                underLock = underLock || isHeld()
                val one = Asked(service, answer).also(asked::add)
                onAsk(one)
                one::end
            },
            { logged += it },
        )

    private fun isHeld() = services.lock.isHeldByCurrentThread

    @After
    fun after() {
        assertFalse("Android was called under the lock of the class", underLock)
        assertTrue("a line that says more than it may", logged.all { it in LINES })
    }

    private fun ip(text: String): InetAddress = InetAddress.getByName(text)

    private fun ips(vararg texts: String) = texts.map(::ip)

    private fun names() = asked.map { it.service }

    private fun assertGives(
        address: String,
        port: Int = PORT,
    ) = assertEquals(InetSocketAddress(ip(address), port), services.next(0))

    private fun assertGivesNothing() = assertNull(services.next(0))

    @Test
    fun oneServiceIsLookedUpAtATime() {
        listOf("a", "b", "c").forEach(services::found)
        assertEquals(listOf("a"), names())
        asked[0].answer(ips(ONE), PORT)
        assertEquals(listOf("a", "b"), names())
        asked[1].answer(ips(TWO), PORT)
        assertEquals(listOf("a", "b", "c"), names())
        assertGives(ONE)
        assertGives(TWO)
        assertGivesNothing()
        assertEquals("ended although answered", 0, asked.sumOf { it.ends })
    }

    @Test
    fun oneThatFailsMakesRoomForTheNext() {
        listOf("a", "b").forEach(services::found)
        asked[0].answer(null, 0)
        asked[1].answer(ips(ONE), PORT)
        assertGives(ONE)
        assertEquals(listOf("hand-off: look-up failed"), logged)
    }

    @Test
    fun oneThatAndroidRefusesWithAThrowMakesRoomForTheNext() {
        onAsk = { if (it.service != "c") throw IllegalStateException("no") }
        listOf("a", "b", "c").forEach(services::found)
        assertEquals(listOf("a", "b", "c"), names())
        asked[2].answer(ips(ONE), PORT)
        assertGives(ONE)
        assertEquals(List(2) { "hand-off: IllegalStateException" }, logged)
    }

    @Test
    fun theFirstAddressAnotherDeviceCanReachIsTaken() {
        services.found("a")
        asked[0].answer(ips("fe80::7", "2001:db8::7", "127.0.0.1", TWO, ONE), PORT)
        assertGives(TWO)
        assertGivesNothing()
    }

    @Test
    fun anAnswerWithNoAddressOrPortToDialIsPassedOver() {
        val useless = listOf(ips("2001:db8::7", "fe80::7") to PORT, ips() to PORT, ips(ONE) to 0, ips(ONE) to -1, ips(ONE) to 65_536)
        repeat(useless.size + 1) { services.found("$it") }
        useless.forEachIndexed { i, (addresses, port) -> asked[i].answer(addresses, port) }
        assertGivesNothing()
        asked[useless.size].answer(ips(ONE), 65_535)
        assertGives(ONE, 65_535)
        assertTrue(logged.isEmpty())
    }

    /** Android names a service again for each announcement. */
    @Test
    fun anAddressIsGivenOnceAndAnotherPortOfItToo() {
        for ((address, port) in listOf(ONE to 1, ONE to 1, ONE to 2, TWO to 1, ONE to 1)) {
            services.found("a")
            asked.last().answer(ips(address), port)
        }
        assertGives(ONE, 1)
        assertGives(ONE, 2)
        assertGives(TWO, 1)
        assertGivesNothing()
        services.found("a")
        asked.last().answer(ips(ONE), 1)
        assertGivesNothing()
    }

    @Test
    fun onlyTheFirstAnswerCounts() {
        listOf("a", "b", "c").forEach(services::found)
        asked[0].answer(ips(ONE), PORT)
        asked[0].answer(ips(TWO), PORT)
        asked[0].answer(null, 0)
        assertEquals("the second is still being looked up", listOf("a", "b"), names())
        assertGives(ONE)
        assertGivesNothing()
        assertTrue(logged.isEmpty())
    }

    // The wait.

    /** Waits on a thread of its own, and is there once it does. */
    private inner class Waiter(
        private val limitMs: Long = 3_600_000,
    ) {
        private val got = arrayOf<Any?>("nothing yet")
        private val began = System.nanoTime()

        @Volatile private var tookMs = 0L
        private val thread =
            thread(isDaemon = true) {
                got[0] = services.next(limitMs)
                tookMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - began)
            }

        fun awaitWaiting() = apply { eventually("the wait") { thread.state == Thread.State.TIMED_WAITING } }

        fun assertGets(
            what: InetSocketAddress?,
            notBeforeMs: Long = 0,
        ) {
            thread.join(20_000)
            assertFalse("the wait goes on", thread.isAlive)
            assertEquals(what, got[0])
            assertTrue("after $tookMs ms", tookMs >= notBeforeMs)
        }
    }

    @Test
    fun aWaitEndsWithTheFirstAddress() {
        val waiter = Waiter().awaitWaiting()
        services.found("a")
        asked[0].answer(ips("fe80::7"), PORT)
        waiter.awaitWaiting()
        services.found("a")
        asked[1].answer(ips(ONE), PORT)
        waiter.assertGets(InetSocketAddress(ip(ONE), PORT))
    }

    /** The next run starts at once, so whatever goes wrong must not end the wait. */
    @Test
    fun aWaitWithNoAddressLastsItsWholeLimit() {
        val waiter = Waiter(2_000).awaitWaiting()
        listOf("a", "b").forEach(services::found)
        asked[0].answer(null, 0)
        asked[1].answer(ips("fe80::7"), PORT)
        waiter.assertGets(null, notBeforeMs = 2_000)
    }

    @Test
    fun aCancelEndsTheWaitAndTheOnesAfterItAndNothingElse() {
        listOf("a", "b").forEach(services::found)
        val waiter = Waiter().awaitWaiting()
        services.cancel()
        waiter.assertGets(null)
        asked[0].answer(ips(ONE), PORT)
        Waiter().assertGets(null)
        assertEquals("looked up after the cancel", listOf("a"), names())
        assertEquals("given back before the stop", 0, asked[0].ends)
    }

    // The stop.

    @Test
    fun aStopEndsTheLookUpThatRunsAndNoAnswerChangesAnythingAfterIt() {
        listOf("a", "b").forEach(services::found)
        services.stop()
        assertEquals(1, asked[0].ends)
        asked[0].answer(ips(ONE), PORT)
        services.found("c")
        services.stop()
        assertGivesNothing()
        assertEquals(listOf("a"), names())
        assertEquals("ended once", 1, asked[0].ends)
    }

    /** The line of the attempt's end is written by then, and is to be the last. */
    @Test
    fun aLookUpThatFailsAfterTheStopIsNotLogged() {
        services.found("a")
        services.stop()
        asked[0].answer(null, 0)
        assertTrue(logged.isEmpty())
    }

    @Test
    fun aStopAfterACancelStillEndsTheLookUp() {
        services.found("a")
        services.cancel()
        services.stop()
        assertEquals(1, asked[0].ends)
    }

    @Test
    fun aStopEndsNoLookUpThatWasAnswered() {
        services.found("a")
        asked[0].answer(ips(ONE), PORT)
        services.stop()
        assertEquals(0, asked[0].ends)
        assertGivesNothing()
    }

    /** What would end it is not there yet when the stop looks. */
    @Test
    fun aLookUpThatBeginsAsTheRunIsStoppedIsEndedOnce() {
        onAsk = { services.stop() }
        services.found("a")
        assertEquals(1, asked[0].ends)
        services.stop()
        assertEquals(1, asked[0].ends)
    }

    @Test
    fun oneThatIsAnsweredBeforeAndroidReturnsIsNotEnded() {
        onAsk = { it.answer(ips(ONE), PORT) }
        services.found("a")
        assertGives(ONE)
        services.stop()
        assertEquals(0, asked[0].ends)
    }

    @Test
    fun anEndThatThrowsIsLogged() {
        services.found("a")
        onEnd = { throw IllegalStateException("no") }
        services.stop()
        assertEquals(listOf("hand-off: IllegalStateException"), logged)
    }

    private companion object {
        const val ONE = "192.0.2.7"
        const val TWO = "192.0.2.8"
        const val PORT = 61_471
        val LINES = listOf("hand-off: look-up failed", "hand-off: IllegalStateException")
    }
}

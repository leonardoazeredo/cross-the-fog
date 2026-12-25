package codes.madera.crossfog.watch.link

import codes.madera.crossfog.link.CloseReason
import codes.madera.crossfog.link.ItemKind
import codes.madera.crossfog.link.ItemRef
import codes.madera.crossfog.link.Refusal
import codes.madera.crossfog.link.RouteOffer
import codes.madera.crossfog.link.spkiHash
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.net.InetSocketAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.thread

/**
 * One attempt, step by step: what it asks for, every way out of it and a stop in each. [HandOffRig.close] checks what
 * each may leave.
 */
class WatchHandOffTest {
    @get:Rule val tmp: TemporaryFolder = TemporaryFolder()

    private val opened = mutableListOf<AutoCloseable>()
    private val phone = TestPhone().also(opened::add)
    private lateinit var rig: HandOffRig
    private val clock get() = rig.clock as ManualClock

    private fun newRig() = HandOffRig(tmp.newFolder())

    @Before
    fun before() {
        rig = newRig()
    }

    /** A rig of its own for each of [cases], as each leaves another state. */
    private fun <T> forEach(
        cases: Iterable<T>,
        test: (T) -> Unit,
    ) = cases.forEach {
        rig.close()
        rig = newRig()
        try {
            test(it)
        } catch (e: Throwable) {
            throw AssertionError("$it: ${e.message}", e)
        }
    }

    @After
    fun after() {
        try {
            rig.close()
        } finally {
            opened.forEach { it.close() }
        }
    }

    private fun silentHost() = TestHost().also(opened::add)

    private fun attempt() {
        rig.handOff.walkSaved()
        rig.awaitIdle()
    }

    private fun assertPinIsThere() = assertArrayEquals(HandOffKeys.phone.spkiHash(), rig.link.pins.get())

    /** Steps by which something is asked for or used. */
    private fun taken(steps: List<String>): List<String> {
        val uses = listOf("await", "next", "socket", "dial")
        return steps.filter { it.startsWith("+") || it in uses }
    }

    // Before anything that costs battery.

    @Test
    fun aWatchThatIsNotPairedAsksForNothing() {
        rig.link.pins.clear()
        attempt()
        assertEquals(listOf("thread"), rig.steps.toList())
    }

    @Test
    fun aPinWhoseKeyIsGoneStaysUntilTheLinkRowLooksAndNothingIsAskedFor() {
        rig.hasKey = false
        attempt()
        assertEquals(listOf("thread", "key?"), rig.steps.toList())
        assertEquals(listOf("hand-off: UnrecoverableKeyException"), rig.logged.toList())
        assertPinIsThere()
        assertFalse(rig.link.status().paired)
        assertNull(rig.link.pins.get())
        attempt()
        assertEquals("not paired, so no line", 1, rig.logged.size)
    }

    @Test
    fun aKeyThatReadsAsGoneOnceCostsOneAttemptAndNotThePairing() {
        rig.address = phone.address
        rig.walk(ID_A)
        rig.hasKey = false
        rig.handOff.appOpened()
        rig.awaitIdle()
        assertEquals(emptyList<String>(), taken(rig.steps))
        assertPinIsThere()
        rig.hasKey = true
        clock.move(15_000)
        rig.handOff.appOpened()
        eventually("the walk at the phone") { ID_A in phone.stored }
        phone.hangUp()
        rig.awaitIdle()
        assertFalse(rig.isQueued(ID_A))
    }

    @Test
    fun thePairingIsAskedForBeforeTheKeyAndTheKeyBeforeAnyPart() {
        rig.hasWifi = false
        attempt()
        assertEquals(listOf("thread", "key?", "load", "+wake", "+net", "await", "-net", "-wake"), rig.steps.toList())
    }

    @Test
    fun aKeyThatDoesNotLoadEndsTheAttemptBeforeWifiAndCountsAsOneThatFailed() {
        rig.walk(ID_A)
        rig.at["load"] = { throw IllegalStateException("the link identity has no key") }
        attempt()
        assertEquals(emptyList<String>(), taken(rig.steps))
        assertPinIsThere()
        assertTrue(rig.isQueued(ID_A))
        assertEquals(listOf("hand-off: IllegalStateException"), rig.logged.toList())
        rig.handOff.appOpened()
        rig.awaitIdle()
        assertEquals("the app's trigger waits", 1, rig.count("load"))
        attempt()
        assertEquals("a saved walk does not", 2, rig.count("load"))
        rig.assertServes(phone, ID_B)
    }

    // The search.

    @Test
    fun theNetworkGets90SecondsAndADialAndTheNextAddress5() {
        rig.address = phone.address
        rig.refusing += phone.address
        attempt()
        assertEquals(listOf("await" to 90_000L, "dial" to 5_000L, "next" to 5_000L), rig.limits.take(3))
    }

    @Test
    fun aDiscoveryThatFindsNothingIsStartedAgainEvery5SecondsFor60() {
        attempt()
        assertEquals(12, rig.runs.size)
        assertEquals(12, rig.count("next"))
        assertEquals("the lock is taken once", 1, rig.count("+multi"))
        assertEquals(0, rig.dialled.size)
        assertEquals(listOf("-disc", "-multi", "-net", "-wake"), rig.steps.takeLast(4))
    }

    /** The limits of the waits reach to the end of the 60 s, not past it. */
    @Test
    fun theLastWaitIsWhatIsLeftOfThe60Seconds() {
        rig.at["next"] = {
            rig.at.remove("next")
            rig.found += silentAddress
            clock.move(3_000)
        }
        rig.refusing += silentAddress
        attempt()
        val limits = rig.limits.filter { (wait, _) -> wait == "next" }.map { (_, limit) -> limit }
        // The first answered after 3 s; the others waited their limits out.
        assertEquals(60_000L, 3_000L + limits.drop(1).sum())
        assertEquals(2_000L, limits.last())
    }

    @Test
    fun aWaitForAnAddressIsNeverOfNoTimeAtAll() {
        rig.at["+disc"] = { clock.move(60_000) }
        attempt()
        assertEquals("next" to 1L, rig.limits.last())
        assertEquals(1, rig.runs.size)
    }

    @Test
    fun noDialBeginsAfterThe60Seconds() =
        forEach(listOf(59_999L to 1, 60_000L to 0)) { (at, dials) ->
            rig.found += silentAddress
            rig.refusing += silentAddress
            rig.at["next"] = {
                rig.at.remove("next")
                clock.move(at)
            }
            attempt()
            assertEquals(dials, rig.dialled.size)
        }

    /** An address nothing listens on; each dial of it is refused by the rig. */
    private val silentAddress = InetSocketAddress(LOOPBACK, 9)

    @Test
    fun anAddressIsDialledOnceAndAnotherPortOfTheSameHostToo() {
        val other = InetSocketAddress(LOOPBACK, 10)
        rig.found += listOf(silentAddress, silentAddress, other, silentAddress)
        rig.refusing += listOf(silentAddress, other)
        attempt()
        assertEquals(listOf(silentAddress, other), rig.dialled.toList())
    }

    /** The driver alone would wait for the end of the host's stream, here for a clock that stands still. */
    @Test
    fun aHostThatSaysNothingIsCutAsSoonAsItsHandshakeIsOver() {
        rig.close()
        rig = HandOffRig(tmp.newFolder(), config = PATIENT.copy(handshakeTimeoutMs = 50))
        val greeted = CountDownLatch(1)
        val silent =
            TestHost {
                it.getInputStream().read()
                greeted.countDown()
            }.also(opened::add)
        rig.address = silent.address
        rig.found += phone.address
        rig.walk(ID_A)
        rig.handOff.walkSaved()
        greeted.within("the start of the handshake")
        // Once, or it could be the phone's handshake that runs out.
        clock.move(50)
        eventually("the timeout") { rig.reasons.isNotEmpty() }
        assertEquals(CloseReason.TIMEOUT, rig.reasons.first().reason)
        eventually("the walk at the phone") { ID_A in phone.stored }
        phone.hangUp()
        rig.awaitIdle()
    }

    // A session.

    @Test
    fun aReadySessionHoldsOnlyWifiAndTheWakeLock() {
        rig.found += phone.address
        rig.walk(ID_A)
        rig.handOff.walkSaved()
        rig.awaitStep("put")
        assertEquals(listOf("-disc", "-multi", "put"), rig.steps.filter { it.startsWith("-") || it == "put" })
        eventually("the walk at the phone") { ID_A in phone.stored }
        phone.hangUp()
        rig.awaitIdle()
        assertEquals(listOf("-net", "-wake"), rig.steps.takeLast(2))
    }

    @Test
    fun theNetworkIsGivenBackOnlyAfterTheDriversEnd() {
        val gate = rig.gate()
        phone.beforeEnd = gate::hold
        rig.address = phone.address
        rig.handOff.walkSaved()
        rig.awaitStep("ready")
        phone.hangUp()
        rig.awaitStep("closed")
        gate.awaitArrival("the phone's end of its output")
        // Its thread waits for the driver, and for nothing else.
        eventually("the wait") { attemptThread()?.state == Thread.State.WAITING }
        assertEquals(0, rig.count("-net"))
        gate.open()
        rig.awaitIdle()
        assertEquals(1, rig.count("-net"))
    }

    private fun attemptThread() = Thread.getAllStackTraces().keys.firstOrNull { it.name == "link-hand-off" }

    // The ways out.

    private val faults =
        listOf<() -> Throwable>(
            { IllegalStateException() },
            { OutOfMemoryError() },
        )

    /** Every part, on the way over a refused last address to discovery and a session. */
    @Test
    fun aThrowFromAnyPartEndsTheAttemptAndEverythingElseIsGivenBack() {
        val parts =
            listOf("+wake", "+net", "await", "+multi", "+disc", "next", "socket", "dial", "streams", "start") +
                listOf("-disc", "-multi", "-net", "-wake")
        forEach(parts.flatMap { part -> faults.map { part to it } }) { (part, fault) ->
            rig.found += phone.address
            rig.walk(ID_A)
            // Any phone would confirm the walk, and with the "-" parts the session goes on.
            phone.onStore = { if (it == ID_A) error("the phone cannot store it") }
            rig.at[part] = {
                rig.at.remove(part)
                throw fault()
            }
            attempt()
            assertTrue("the throw is logged", "hand-off: ${fault().javaClass.simpleName}" in rig.logged)
            assertPinIsThere()
            assertTrue(rig.isQueued(ID_A))
            phone.onStore = {}
            rig.assertServes(phone, ID_B)
            phone.stored.clear()
        }
    }

    /** Not one that ends the attempt: a full disk must not stop the walks that would free it. */
    @Test
    fun anAddressStoreOrAReleaseThatThrowsDoesNotStopTheWalk() =
        forEach(listOf("get", "put", "-disc", "-multi")) { step ->
            rig.found += phone.address
            rig.walk(ID_A)
            rig.at[step] = { throw IllegalStateException() }
            rig.handOff.walkSaved()
            eventually("the walk at the phone") { ID_A in phone.stored }
            rig.awaitStep(step)
            phone.hangUp()
            rig.awaitIdle()
            assertEquals("one attempt", 1, rig.count("+net"))
            assertEquals(listOf("hand-off: IllegalStateException", "hand-off: closed PEER_CLOSED"), rig.logged.toList())
            assertEquals(0, rig.link.outbox.queuedCount())
            phone.stored.clear()
        }

    /** The wait of [step] ends by the cancel alone, as nothing else lets it go. */
    private fun holdUntilCancelled(step: String) {
        rig.at[step] = {
            rig.at.remove(step)
            when (step) {
                "await" -> rig.requests.last().cancelled
                "next" -> rig.runs.last().cancelled
                else -> rig.sockets.last().closed
            }.within("the end of the wait at $step")
        }
    }

    private fun lose() = rig.requests.last().onLost()

    /** What ends an attempt from outside, and the line that says so. */
    private class End(
        private val name: String,
        val line: String,
        val now: () -> Unit,
    ) {
        override fun toString() = name
    }

    private val ends =
        listOf(
            End("a stop", "hand-off: stopped") { rig.handOff.stop() },
            End("a lost network", "hand-off: network lost") { lose() },
        )

    /** A session that is ready outlasts this one. */
    private val leaving = End("leaving", "hand-off: left") { rig.handOff.left() }

    private val endsOfEachWait =
        listOf("await", "dial", "next").flatMap { step -> (ends + leaving).map { step to it } }

    /** A dial that waits, not one that is refused: the address is one the stop must reach by closing the socket. */
    @Test
    fun aStopALostNetworkAndLeavingEndEachWaitAtOnceAndNothingIsTakenAfter() =
        forEach(endsOfEachWait) { (step, end) ->
            if (step == "dial") rig.address = phone.address
            rig.found += phone.address
            holdUntilCancelled(step)
            rig.handOff.walkSaved()
            // Once the request is there its handle is known; a lost network can be told from then on.
            rig.awaitStep(step)
            end.now()
            rig.awaitIdle()
            assertEquals(emptyList<String>(), taken(rig.steps.dropWhile { it != step }.drop(1)))
            assertEquals("what the end broke is not news", listOf(end.line), rig.logged.toList())
        }

    @Test
    fun aCancelThatThrowsIsLoggedAndTheStopReturns() =
        forEach(listOf("await", "next")) { step ->
            holdUntilCancelled(step)
            rig.onCancel = { throw IllegalStateException() }
            rig.handOff.walkSaved()
            rig.awaitStep(step)
            rig.handOff.stop()
            rig.awaitIdle()
            // On two threads: the wait is over before the throw.
            assertEquals(listOf("hand-off: IllegalStateException", "hand-off: stopped"), rig.logged.sorted())
            rig.onCancel = {}
        }

    /** The driver then ends without a word of how the session did. */
    @Test
    fun aSessionThatCannotBeMadeMeansTheNextAddress() {
        rig.address = phone.address
        rig.at["session"] = { throw IllegalStateException() }
        attempt()
        assertEquals("link session: IllegalStateException", rig.logged.first())
        assertEquals(0, rig.reasons.size)
        assertEquals(listOf("-disc", "-multi", "-net", "-wake"), rig.steps.takeLast(4))
        rig.assertServes(phone, ID_A)
    }

    /** Those that cannot be cut short: the step ends as it does, and the attempt goes no further. */
    @Test
    fun nothingIsTakenAfterAStopAtAnyOtherStep() {
        val steps =
            listOf("thread", "key?", "load", "+wake", "+net", "get") +
                listOf("+multi", "+disc", "socket", "streams", "start", "-disc")
        forEach(steps) { step ->
            if (step != "-disc") rig.found += phone.address
            val gate = rig.holdAt(step)
            val trigger = thread { rig.handOff.walkSaved() }
            gate.awaitArrival(step)
            rig.handOff.stop()
            gate.open()
            trigger.join()
            rig.awaitIdle()
            assertEquals(emptyList<String>(), taken(rig.steps.dropWhile { it != step }.drop(1)))
            assertEquals(0, rig.count("ready"))
        }
    }

    @Test
    fun aHostThatSaysNothingIsCutByAStopByALostNetworkAndByLeaving() =
        forEach(ends + leaving) { end ->
            val silent = silentHost()
            rig.address = silent.address
            rig.handOff.walkSaved()
            eventually("the connection") { silent.accepted == 1 }
            rig.awaitStep("start")
            end.now()
            rig.awaitIdle()
            assertEquals(1, rig.dialled.size)
        }

    @Test
    fun aReadySessionIsClosedByAStopAndByALostNetworkAndTheWalkInFlightStays() =
        forEach(ends) { end ->
            val gate = rig.gate()
            phone.onStore = { gate.hold() }
            rig.address = phone.address
            rig.walk(ID_A)
            rig.handOff.walkSaved()
            gate.awaitArrival("the walk at the phone")
            end.now()
            rig.awaitStep("closed")
            gate.open()
            rig.awaitIdle()
            assertEquals(CloseReason.LOCAL, rig.reasons.single().reason)
            assertTrue(rig.isQueued(ID_A))
            assertEquals("nothing counts against the walk", emptyList<String>(), rig.ledgerTexts.toList())
            assertEquals(listOf("hand-off: closed LOCAL"), rig.logged.toList())
        }

    /** Only a pairing with another phone, or a start over, does. */
    @Test
    fun aStopAndALostNetworkDoNotCutARunningSession() =
        forEach(ends) { end ->
            val goOn = rig.stopHalfway(phone, ID_A)
            end.now()
            rig.awaitStep("closed")
            assertFalse("cut", rig.sockets.single().isClosed)
            goOn.open()
            rig.awaitIdle()
            assertFalse("a reset", rig.sockets.single().wasReset)
            assertEquals(CloseReason.LOCAL, rig.reasons.single().reason)
        }

    /** The session takes the write that fails for a connection that broke, which would count against the walk. */
    @Test
    fun aCutInTheMiddleOfAWriteDoesNotCountAgainstTheWalk() {
        val gate = rig.gate()
        val writes = AtomicInteger()
        rig.at["write"] = {
            when (writes.incrementAndGet()) {
                100 -> gate.hold()
                // The one before went to a socket that was closed by then.
                101 -> eventually("a write that fails") { rig.logged.any { it.startsWith("link writer: ") } }
            }
        }
        rig.address = phone.address
        rig.walk(ID_A, "g".repeat(LONG_WALK))
        rig.handOff.walkSaved()
        gate.awaitArrival("the middle of the write")
        rig.handOff.forgetPhone()
        gate.open()
        rig.awaitIdle()
        // A reset can get lost, and then the phone waits on.
        phone.hangUp()
        assertEquals("the case that is meant", CloseReason.WRITE_FAILED, rig.reasons.single().reason)
        assertEquals("nothing counts against the walk", emptyList<String>(), rig.ledgerTexts.toList())
        assertTrue(rig.isQueued(ID_A))
        assertEquals(listOf("hand-off: closed LOCAL"), rig.loggedByHandOff)
    }

    /** The link's part of it is over by then. */
    @Test
    fun forgettingThePhoneEndsAtOnceAlsoASessionThatWaitsForThePhonesEnd() {
        val phonesEnd = rig.gate()
        phone.beforeEnd = phonesEnd::hold
        rig.address = phone.address
        rig.handOff.walkSaved()
        rig.awaitStep("ready")
        phone.hangUp()
        rig.awaitStep("closed")
        phonesEnd.awaitArrival("the phone's end")
        rig.handOff.forgetPhone()
        rig.awaitIdle()
        assertTrue("a reset", rig.sockets.single().wasReset)
        assertEquals(listOf("hand-off: closed PEER_CLOSED"), rig.loggedByHandOff)
        phonesEnd.open()
    }

    /** It was cut, and still turns ready from bytes that had arrived. */
    @Test
    fun aSessionThatTurnsReadyAfterTheStopOffersNoWalk() {
        val gate = rig.holdAt("before ready")
        rig.address = phone.address
        rig.walk(ID_A)
        rig.handOff.walkSaved()
        gate.awaitArrival("the ready of the session")
        rig.handOff.stop()
        gate.open()
        rig.awaitIdle()
        assertEquals("the walk was not read", 0, rig.count("read"))
        assertNull(rig.reasons.single().inFlight)
        assertEquals(emptyList<String>(), rig.ledgerTexts.toList())
        assertEquals("it does not count as one that met the phone", listOf("hand-off: stopped"), rig.loggedByHandOff)
    }

    /** It would wait for that end of its own, and Wi-Fi with it. */
    @Test
    fun aSessionThatTurnsReadyAfterTheEndLosesItsSocketWhateverThePhoneDoes() =
        forEach(ends + leaving) { end ->
            val phonesEnd = rig.gate()
            phone.beforeEnd = phonesEnd::hold
            val gate = rig.holdAt("before ready")
            rig.address = phone.address
            rig.handOff.walkSaved()
            gate.awaitArrival("the ready of the session")
            end.now()
            gate.open()
            rig.awaitIdle()
            assertEquals(listOf("-net", "-wake"), rig.steps.takeLast(2))
            assertEquals(listOf(end.line), rig.loggedByHandOff)
            phonesEnd.open()
            phone.beforeEnd = {}
        }

    /**
     * Who unpairs clears the pin and then stops; [held] is where the session is by then, always past its look at the
     * pin.
     */
    private fun assertAnUnpairedSessionCarriesNothing(held: String) {
        val route = RouteOffer(ID_C, "Route", "2026-11-16T10:00:00Z", "g".repeat(4_000))
        phone.routes += route
        rig.found += phone.address
        rig.walk(ID_A)
        val pin = rig.gate()
        rig.at["pin"] = {
            // The phone's hello and its route come in one read, so nothing is between them to stop the session.
            if (held != "pin") rig.gather = route.gpx.length
            pin.hold()
        }
        val session = if (held == "pin") pin else rig.holdAt(held).also { pin.open() }
        rig.handOff.walkSaved()
        session.awaitArrival("the session at $held")
        rig.gather = 0
        rig.link.pins.clear()
        rig.handOff.stop()
        session.open()
        rig.awaitIdle()
        assertEquals("walks sent", emptyList<String>(), phone.stored.toList())
        assertEquals("a walk was read", 0, rig.count("read"))
        assertEquals("routes saved", emptyList<String>(), rig.savedRoutes.toList())
        // A refusal is final: the phone would set the route aside. The end of the session only makes it try again.
        val turnedAway = if (held == "pin") null else ItemRef(ItemKind.ROUTE, route.routeId)
        assertEquals("the route that ended the session", turnedAway, rig.reasons.single().failed)
        eventually("the phone's end of the session") { phone.ends.isNotEmpty() }
        assertEquals("refusals", emptyList<Refusal>(), phone.refusals.toList())
        // At the pin the watch's hello may still go out, and the phone may have offered its route by the end or not.
        if (held != "pin") assertEquals("unconfirmed at the phone", turnedAway, phone.ends.single().inFlight)
        assertEquals("the phone keeps it", listOf(route), phone.routes.toList())
        assertEquals("addresses stored", emptyList<InetSocketAddress>(), rig.stored.toList())
        assertEquals("nothing counts against the walk", emptyList<String>(), rig.ledgerTexts.toList())
        assertEquals(listOf("-disc", "-multi", "-net", "-wake"), rig.steps.filter { it.startsWith("-") })
    }

    @Test
    fun aStopEndsASessionThatHasLookedAtThePin() = assertAnUnpairedSessionCarriesNothing("pin")

    @Test
    fun aStopJustBeforeReadyLetsNothingInThatHadArrived() = assertAnUnpairedSessionCarriesNothing("before ready")

    /** The phone has just answered there, and the next attempt can do without a search. */
    @Test
    fun aNetworkLostWhileDiscoveryIsGivenBackStillStoresTheAddress() =
        forEach(listOf("-disc", "-multi")) { step ->
            rig.found += phone.address
            val gate = rig.holdAt(step)
            rig.handOff.walkSaved()
            gate.awaitArrival(step)
            assertEquals("the session is ready", 1, rig.count("before ready"))
            lose()
            gate.open()
            rig.awaitIdle()
            assertTrue("the address is stored once", rig.stored.toList() == listOf(phone.address))
        }

    @Test
    fun aStopWhileDiscoveryIsGivenBackStoresNoAddress() =
        forEach(listOf("-disc", "-multi")) { step ->
            rig.found += phone.address
            val gate = rig.holdAt(step)
            rig.handOff.walkSaved()
            gate.awaitArrival(step)
            assertEquals("the session is ready", 1, rig.count("before ready"))
            // The other end that came first makes no difference.
            if (step == "-multi") lose()
            rig.handOff.stop()
            gate.open()
            rig.awaitIdle()
            assertEquals(0, rig.count("put"))
        }

    @Test
    fun aWalkReadWhileTheSessionIsStoppedIsNotOffered() {
        rig.address = phone.address
        rig.walk(ID_A)
        val gate = rig.holdAt("read")
        rig.handOff.walkSaved()
        gate.awaitArrival("the read of the walk")
        rig.link.pins.clear()
        rig.handOff.stop()
        gate.open()
        rig.awaitIdle()
        assertEquals("the session was ready", 1, rig.count("ready"))
        assertNull(rig.reasons.single().inFlight)
        eventually("the phone's end of the session") { phone.ends.isNotEmpty() }
        assertEquals(emptyList<String>(), phone.stored.toList())
        assertTrue(rig.isQueued(ID_A))
        assertEquals("nothing counts against the walk", emptyList<String>(), rig.ledgerTexts.toList())
    }

    @Test
    fun aStopWithNothingRunningDoesNothing() {
        rig.handOff.stop()
        rig.handOff.stop()
        rig.assertServes(phone, ID_A)
        rig.handOff.stop()
        rig.assertServes(phone, ID_B)
    }

    // Another phone.

    private val old = InetSocketAddress(LOOPBACK, 11)

    /** The address is gone, and the next attempt asks discovery and stores what it finds. */
    private fun assertTheNextAttemptDiscovers() {
        rig.awaitIdle()
        assertEquals("the address was dropped", 1, rig.count("clear"))
        assertNull(rig.address)
        val dials = rig.dialled.size
        rig.at.clear()
        rig.hasWifi = true
        rig.found.clear()
        rig.found += phone.address
        rig.walk(ID_B)
        rig.handOff.walkSaved()
        eventually("the walk at the phone") { ID_B in phone.stored }
        phone.hangUp()
        rig.awaitIdle()
        assertEquals("one dial, and not of the old address", listOf(phone.address), rig.dialled.drop(dials))
        assertEquals(phone.address, rig.address)
        phone.stored.clear()
    }

    @Test
    fun forgettingThePhoneWithNoAttemptDropsTheAddressOnTheHandOffsThread() {
        rig.address = old
        val gate = rig.gate()
        var on = ""
        rig.at["clear"] = {
            on = Thread.currentThread().name
            gate.hold()
        }
        // It has returned while the clear is held.
        rig.handOff.forgetPhone()
        gate.awaitArrival("the clear")
        gate.open()
        rig.awaitIdle()
        assertEquals("link-hand-off", on)
        assertEquals("no attempt is made for it", emptyList<String>(), taken(rig.steps))
        assertTheNextAttemptDiscovers()
    }

    /** Each way over which an attempt can hold the old address, or be about to store it. */
    @Test
    fun forgettingThePhoneInAnAttemptEndsItAndDropsTheAddressAfterIt() =
        forEach(listOf("load", "await", "get", "dial", "before ready", "ready", "put", "-net")) { step ->
            if (step == "put") rig.found += phone.address else rig.address = phone.address
            // Else a session would run, and the parts be held, until somebody ends it.
            rig.hasWifi = step != "-net"
            val gate = rig.holdAt(step)
            rig.handOff.walkSaved()
            gate.awaitArrival(step)
            rig.handOff.forgetPhone()
            assertEquals("not before the attempt is over", 0, rig.count("clear"))
            gate.open()
            rig.awaitIdle()
            assertEquals(listOf(if (step == "load") "load" else "-wake", "clear"), rig.steps.takeLast(2))
            assertTheNextAttemptDiscovers()
        }

    /** The walk's trigger comes after the pairing, so it counts, and waits for the clear. */
    @Test
    fun aWalkSavedAfterThePhoneWasForgottenWaitsForTheClear() =
        forEach(listOf("await", "clear")) { step ->
            rig.address = old
            val gate = rig.holdAt(step)
            if (step == "await") rig.handOff.walkSaved() else rig.handOff.forgetPhone()
            gate.awaitArrival(step)
            if (step == "await") rig.handOff.forgetPhone()
            rig.found += phone.address
            rig.walk(ID_A)
            rig.handOff.walkSaved()
            gate.open()
            eventually("the walk at the phone") { ID_A in phone.stored }
            phone.hangUp()
            rig.awaitIdle()
            assertEquals("the old address was never dialled", listOf(phone.address), rig.dialled.toList())
            phone.stored.clear()
        }

    @Test
    fun aClearThatThrowsIsLoggedAndTheNextAttemptRuns() {
        rig.at["clear"] = { throw IllegalStateException() }
        rig.handOff.forgetPhone()
        rig.awaitIdle()
        assertEquals(listOf("hand-off: IllegalStateException"), rig.logged.toList())
        rig.assertServes(phone, ID_A)
    }

    /** Calls [after] once its next holder on the hand-off's thread has let go of it. */
    private class HookedLock(
        private val after: () -> Unit,
    ) : ReentrantLock() {
        private val called = AtomicBoolean()

        override fun unlock() {
            super.unlock()
            if (Thread.currentThread().name == "link-hand-off" && !called.getAndSet(true)) after()
        }
    }

    /** The old phone is forgotten as the thread looks for what to do, and there is no moment in which it is dialled. */
    @Test
    fun noAttemptBeginsBetweenTheLookForAForgetAndTheClear() {
        rig.hasWifi = false
        val lock =
            HookedLock {
                rig.handOff.forgetPhone()
                rig.handOff.walkSaved()
            }
        for ((name, value) in listOf("lock" to lock, "changed" to lock.newCondition())) {
            WatchHandOff::class.java
                .getDeclaredField(name)
                .apply { isAccessible = true }
                .set(rig.handOff, value)
        }
        rig.handOff.walkSaved()
        rig.awaitIdle()
        assertEquals(listOf("thread", "clear", "key?"), rig.steps.take(3))
        assertEquals(1, rig.count("+net"))
    }

    /** Its trigger has started no thread, as this one runs. */
    @Test
    fun aWalkSavedDuringAClearThatThrowsIsStillTriedFor() {
        rig.hasWifi = false
        rig.at["clear"] = {
            rig.at.remove("clear")
            rig.handOff.walkSaved()
            throw IllegalStateException()
        }
        rig.handOff.forgetPhone()
        rig.awaitIdle()
        assertEquals(1, rig.count("+net"))
    }

    /** It was left for the old phone. */
    @Test
    fun aTriggerRememberedBeforeThePhoneWasForgottenIsForgottenToo() {
        rig.hasWifi = false
        val gate = rig.holdAt("-wake")
        rig.handOff.walkSaved()
        gate.awaitArrival("the end of the first")
        rig.handOff.walkSaved()
        rig.handOff.forgetPhone()
        gate.open()
        rig.awaitIdle()
        assertEquals(1, rig.count("+net"))
    }

    @Test
    fun aThreadThatCannotStartLeavesTheClearForTheNextTrigger() {
        rig.address = old
        rig.at["thread"] = { throw OutOfMemoryError() }
        rig.handOff.forgetPhone()
        assertEquals(old, rig.address)
        rig.at.clear()
        rig.hasWifi = false
        attempt()
        assertEquals(listOf("thread", "thread", "clear", "key?"), rig.steps.take(4))
    }

    @Test
    fun lateAnswersOfAnAttemptThatIsOverChangeNothing() {
        attempt()
        val old = rig.requests.single()
        val before = rig.steps.size
        rig.found += phone.address
        old.onLost()
        assertEquals("nothing happens by itself", before, rig.steps.size)
        rig.found.clear()
        // Nor for the attempt that runs by then.
        rig.address = phone.address
        rig.walk(ID_A)
        val gate = rig.holdAt("before ready")
        rig.handOff.walkSaved()
        gate.awaitArrival("the second attempt's session")
        old.onLost()
        old.cancel()
        gate.open()
        eventually("the walk at the phone") { ID_A in phone.stored }
        assertFalse("the session was ended", "closed" in rig.steps)
        phone.hangUp()
        rig.awaitIdle()
    }

    /** They come back from the wait that the stop has ended, with what it was for. */
    @Test
    fun aNetworkOrAnAddressThatComesWithTheStopIsNotUsed() =
        forEach(listOf("await", "next")) { step ->
            rig.found += phone.address
            val gate = rig.holdAt(step)
            rig.handOff.walkSaved()
            gate.awaitArrival(step)
            val stopped = CountDownLatch(1)
            thread { rig.handOff.stop().also { stopped.countDown() } }
            stopped.within("the return of the stop")
            gate.open()
            rig.awaitIdle()
            assertEquals("no socket is made", 0, rig.sockets.size)
            assertEquals(if (step == "await") 0 else 1, rig.count("+multi"))
        }
}

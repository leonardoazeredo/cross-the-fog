package codes.madera.crossfog.watch.link

import codes.madera.crossfog.link.CloseReason
import codes.madera.crossfog.link.spkiHash
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException
import java.util.concurrent.CountDownLatch

/** Leaving and starting over, at every step of an attempt. [PairingRig.close] checks what each may leave. */
class WatchPairingLeaveTest {
    @get:Rule val tmp: TemporaryFolder = TemporaryFolder()

    private lateinit var rig: PairingRig

    private fun newRig() = PairingRig(tmp.newFolder())

    @Before
    fun before() {
        rig = newRig()
    }

    @After
    fun after() = rig.close()

    private fun forEach(
        cases: List<String>,
        test: (String) -> Unit,
    ) = cases.forEach {
        rig.close()
        rig = newRig()
        try {
            test(it)
        } catch (e: Throwable) {
            throw AssertionError("$it: ${e.message}", e)
        }
    }

    // What costs nothing.

    /** The app does both on its main thread at every start, whatever state the link is in. */
    @Test
    fun makingItAndLeavingItIdleTouchNothing() {
        rig.at["pins"] = { error("the link does not build") }
        rig.pairing.leave()
        rig.pairing.leave()
        rig.pairing.again()
        assertEquals(emptyList<String>(), rig.steps.toList())
        assertEquals(listOf(PairingState.Idle), rig.states.toList())
    }

    @Test
    fun aLinkThatDoesNotBuildFailsTheAttempt() {
        rig.at["pins"] = { error("the link does not build") }
        rig.pairing.open()
        rig.awaitState(PairingState.Failed)
        rig.awaitIdle()
        assertEquals(listOf("thread", "pins"), rig.steps.toList())
        rig.assertPairsAgain()
    }

    // Leaving.

    private val beforeTheCode = listOf("pins", "get", "key?", "load", "wifi", "await", "listen", "accept")
    private val inAConnection = listOf("accepted", "session", "start", "before ready", "ready", "put")

    @Test
    fun leavingReturnsAtOnceAndNothingIsShownOrStoredAfterIt() =
        forEach(beforeTheCode + inAConnection) { step ->
            val gate = rig.holdAt(step)
            rig.pairing.open()
            if (step in inAConnection) rig.phone(rig.awaitCode().scanned())
            gate.awaitArrival(step)
            rig.leaveAtOnce()
            val shown = rig.states.size
            val taken = rig.steps.size
            gate.open()
            rig.awaitIdle()
            assertEquals("shown after the leave", shown, rig.states.size)
            // The look for the key is one step. With no pin stored all it can do is make one that nothing relies on.
            val key = if (step == "key?") listOf("load") else emptyList()
            val asked = rig.steps.drop(taken).filter { (it in beforeTheCode && it !in key) || it == "start" }
            assertEquals("asked for after the leave", emptyList<String>(), asked)
            rig.assertStored(null)
            assertEquals("pairing ended: left", rig.logged.last())
            rig.assertPairsAgain()
        }

    /** The wait ends by the cancel alone, as nothing else lets it go. */
    @Test
    fun leavingEndsTheWaitForWifi() {
        rig.at["await"] = {
            rig.at.remove("await")
            val request = rig.requests.last()
            request.cancelled.within("the cancel")
        }
        rig.pairing.open()
        rig.awaitStep("await")
        rig.leaveAtOnce()
        rig.awaitIdle()
        assertEquals("an address that came with the cancel is not used", 0, rig.servers.size)
    }

    @Test
    fun aCancelThatThrowsIsLoggedAndTheLeaveReturns() {
        rig.openToCode()
        rig.at["cancel"] = { error("no request") }
        rig.leaveAtOnce()
        rig.awaitIdle()
        assertTrue("pairing: IllegalStateException" in rig.logged)
    }

    @Test
    fun leavingCutsAHostThatSaysNothing() {
        val code = rig.openToCode()
        LoopbackSocket().use {
            it.connect(code.scanned().address(), 0)
            rig.awaitStep("start")
            rig.leaveAtOnce()
            rig.awaitIdle()
        }
    }

    /** The end finds its connection, though its driver does not run yet: nothing else would ever cut this one. */
    @Test
    fun leavingWhileTheDriverOfAHostThatSaysNothingIsStartedCutsItToo() {
        val gate = rig.holdAt("start")
        val code = rig.openToCode()
        LoopbackSocket().use {
            it.connect(code.scanned().address(), 0)
            gate.awaitArrival("the driver's start")
            rig.leaveAtOnce()
            gate.open()
            rig.awaitIdle()
        }
    }

    /** The session is over by then, so it is the driver that looks at the clock, and at limits it was given itself. */
    @Test
    fun aDriverWhosePhoneHangsEndsWithinTheAttemptsLimits() {
        rig.close()
        rig = PairingRig(tmp.newFolder(), config = ENDLESS.copy(closeTimeoutMs = RUNS_OUT_MS))
        rig.phoneHeldAt(1, rig.openToCode().scanned())
        rig.awaitState(PairingState.Pairing)
        // As much at each look: the first one begins the wait, and the next finds it over.
        rig.at["closed"] = { (rig.clock as ManualClock).run { onRead = { move(RUNS_OUT_MS) } } }
        rig.leaveAtOnce()
        rig.awaitIdle()
    }

    @Test
    fun leavingWhileThePinIsReadKeepsItAndMakesNoKey() {
        rig.stored.put(HandOffKeys.other.spkiHash())
        rig.hasKey = false
        val gate = rig.holdAt("get")
        rig.pairing.open()
        gate.awaitArrival("the look for the pin")
        rig.leaveAtOnce()
        gate.open()
        rig.awaitIdle()
        assertEquals("get", rig.steps.last { it != "release" })
        rig.assertStored(HandOffKeys.other)
        assertEquals(listOf("pairing ended: left"), rig.logged.toList())
    }

    /** One step, which is done to its end: a pin that goes with its key, and a key that nothing relies on yet. */
    @Test
    fun leavingInTheKeysStepAsksForNothingAfterIt() =
        forEach(listOf("clear", "key?", "make", "replace")) { step ->
            val hasOldPin = step == "clear" || step == "key?"
            if (hasOldPin) rig.stored.put(HandOffKeys.other.spkiHash())
            rig.hasKey = step == "replace"
            rig.at["load"] = { error("the link identity has no certificate") }
            val gate = rig.holdAt(step)
            rig.pairing.open()
            gate.awaitArrival(step)
            rig.leaveAtOnce()
            gate.open()
            rig.awaitIdle()
            assertEquals(0, rig.count("wifi"))
            rig.assertStored(null)
            assertEquals("made", 1, rig.count("make") + rig.count("replace"))
            assertEquals(hasOldPin, "pairing cleared: its key is gone" in rig.logged)
            assertEquals("pairing ended: left", rig.logged.last())
            rig.assertPairsAgain()
        }

    /** The look for the address goes on, but what it finds is not how this attempt ended. */
    @Test
    fun leavingAfterItsSocketFailedIsLoggedAsLeft() {
        rig.close()
        // Longer than this test waits for anything: only the callback ends the look.
        rig = PairingRig(tmp.newFolder(), acceptMs = 60_000)
        rig.at["listen"] = { throw IOException() }
        rig.pairing.open()
        eventually("the failure of the socket") { "pairing: IOException" in rig.logged }
        rig.leaveAtOnce()
        rig.requests.single().onLost()
        rig.awaitIdle()
        assertEquals(listOf("pairing: IOException", "pairing ended: left"), rig.logged.toList())
    }

    /** Who shows what is stored has to look again then, as the leave itself waited for nothing. */
    @Test
    fun anAttemptThatWasLeftIsOverOnlyOnceItsStoreIsDone() {
        val gate = rig.holdAt("store")
        rig.phone(rig.openToCode().scanned())
        gate.awaitArrival("the store")
        rig.leaveAtOnce()
        assertEquals(0, rig.pairing.attemptsOver.value)
        rig.assertStored(null)
        gate.open()
        eventually("the attempt's end") { rig.pairing.attemptsOver.value == 1 }
        rig.assertStored(HandOffKeys.phone)
    }

    /** The driver can take as long as its limits to end, and nobody may connect to a code that is no longer shown. */
    @Test
    fun leavingInAConnectionClosesTheServerBeforeTheDriverHasEnded() {
        val gate = rig.holdAt("closed")
        rig.phoneHeldAt(1, rig.openToCode().scanned())
        rig.leaveAtOnce()
        gate.awaitArrival("the end of the session")
        eventually("the server's end") { rig.servers.single().isClosed }
        assertEquals("the driver has ended", 0, rig.count("release"))
    }

    @Test
    fun leavingEndsAPairingWhoseCodeWasAcceptedAndStoresNothing() {
        rig.stored.put(HandOffKeys.other.spkiHash())
        val (phone, gate) = rig.phoneHeldAt(3, rig.openToCode().scanned())
        rig.leaveAtOnce()
        eventually("the end of the watch's session") { rig.reasons.isNotEmpty() }
        assertEquals(CloseReason.LOCAL, rig.reasons.single())
        gate.open()
        phone.awaitEnd()
        assertTrue("the phone holds the watch's key", phone.pins.get() == null)
        rig.awaitIdle()
        rig.assertStored(HandOffKeys.other)
    }

    /** A return would tell the phone that it is paired. */
    @Test
    fun aStoreThatIsAskedAfterTheLeaveWritesNothingAndThePhoneDoesNotPair() {
        val gate = rig.holdAt("put")
        val phone = rig.phone(rig.openToCode().scanned())
        gate.awaitArrival("the session's store")
        rig.leaveAtOnce()
        gate.open()
        phone.awaitEnd()
        assertTrue("the phone holds the watch's key", phone.pins.get() == null)
        rig.awaitIdle()
        assertEquals(CloseReason.STORE_FAILED, rig.reasons.single())
        assertEquals(0, rig.count("store"))
        assertEquals(0, rig.count("replaced"))
    }

    /** The watch holds the phone's key then, so the phone must get its last message too. */
    @Test
    fun aStoreThatHangsHoldsUpNoLeaveAndThePairingStands() =
        forEach(listOf("store", "stored", "replaced")) { step ->
            rig.stored.put(HandOffKeys.other.spkiHash())
            val gate = rig.holdAt(step)
            val phone = rig.phone(rig.openToCode().scanned())
            gate.awaitArrival(step)
            rig.leaveAtOnce()
            assertEquals("Wi-Fi is held until the driver's end", 0, rig.count("release"))
            // One more, which waits for it.
            rig.pairing.open()
            assertEquals(PairingState.Starting, rig.state)
            assertEquals(1, rig.count("pins"))
            gate.open()
            phone.assertPairs()
            rig.assertStored(HandOffKeys.phone)
            assertEquals("another phone's all the same", 1, rig.count("replaced"))
            val code = rig.awaitCode()
            assertEquals("the old attempt shows nothing", 0, rig.states.count { it is PairingState.Ended })
            rig.phone(code.scanned()).assertPairs()
            rig.awaitState(PairingState.Paired)
        }

    /** Each of these comes after the leave: from the network and from the session. */
    @Test
    fun lateAnswersOfAnAttemptThatWasLeftChangeNothing() {
        val gate = rig.holdAt("before ready")
        rig.phone(rig.openToCode().scanned())
        gate.awaitArrival("the ready of the session")
        rig.leaveAtOnce()
        rig.pairing.open()
        gate.open()
        val code = rig.awaitCode()
        rig.requests.first().onLost()
        assertEquals(2, rig.requests.size)
        rig.phone(code.scanned()).assertPairs()
        rig.awaitState(PairingState.Paired)
        assertEquals("only the second's", 1, rig.states.count { it == PairingState.Pairing })
    }

    // Starting.

    @Test
    fun openingTwiceIsOneAttempt() {
        val gate = rig.holdAt("pins")
        rig.pairing.open()
        gate.awaitArrival("the attempt")
        rig.pairing.open()
        rig.pairing.again()
        gate.open()
        val code = rig.awaitCode()
        rig.pairing.open()
        rig.pairing.again()
        rig.phone(code.scanned()).assertPairs()
        rig.awaitState(PairingState.Paired)
        // An ended state is not the start.
        rig.pairing.open()
        rig.awaitIdle()
        assertEquals(1, rig.requests.size)
        assertEquals(PairingState.Paired, rig.state)
    }

    @Test
    fun askingTwiceForAnotherIsOneMore() {
        rig.hasWifi = false
        rig.pairing.open()
        rig.awaitState(PairingState.NoWifi)
        val gate = rig.holdAt("pins")
        rig.pairing.again()
        rig.pairing.again()
        assertEquals(PairingState.Starting, rig.state)
        gate.awaitArrival("the second attempt")
        rig.pairing.again()
        gate.open()
        rig.awaitState(PairingState.NoWifi)
        rig.awaitIdle()
        // Counted where each begins: one that was replaced would ask for no Wi-Fi.
        assertEquals(2, rig.count("pins"))
    }

    /** The driver of the first still runs: its last message may be on its way. */
    @Test
    fun anotherOneAskedForBeforeTheFirstHasClosedWaitsForItsEnd() {
        val gate = rig.holdAt("closed")
        val first = rig.phone(rig.openToCode().scanned())
        rig.awaitState(PairingState.Paired)
        gate.awaitArrival("the end of the session")
        rig.pairing.again()
        assertEquals(PairingState.Starting, rig.state)
        assertEquals(1, rig.requests.size)
        gate.open()
        first.assertPairs()
        rig.awaitCode()
        val names = rig.states.map { it.toString().substringBefore('(') }
        assertEquals(listOf("Paired", "Starting", "Showing"), names.takeLast(3))
    }

    @Test
    fun openingStraightAfterLeavingStartsAnotherAttemptOnTheSameThread() {
        val gate = rig.holdAt("release")
        rig.openToCode()
        rig.pairing.leave()
        gate.awaitArrival("the release of Wi-Fi")
        rig.pairing.open()
        // Left and opened again before its turn: only the last one runs.
        rig.pairing.leave()
        rig.pairing.open()
        assertEquals(PairingState.Starting, rig.state)
        gate.open()
        rig.awaitCode()
        assertEquals(2, rig.requests.size)
        assertEquals(1, rig.count("thread"))
    }

    /** It must not be taken for the one that is being left. */
    @Test
    fun whoHearsOfALeaveCanOpenAgainFromThere() {
        rig.openToCode()
        rig.onState = {
            if (it == PairingState.Idle) {
                rig.onState = {}
                rig.pairing.open()
            }
        }
        rig.pairing.leave()
        eventually("another code") { rig.states.count { it is PairingState.Showing } == 2 }
        rig.phone(rig.awaitCode().scanned()).assertPairs()
    }

    @Test
    fun oneThatWasLeftBeforeItsTurnNeverRuns() {
        val gate = rig.holdAt("release")
        rig.openToCode()
        rig.pairing.leave()
        gate.awaitArrival("the release of Wi-Fi")
        rig.pairing.open()
        rig.pairing.leave()
        gate.open()
        rig.awaitIdle()
        assertEquals(1, rig.requests.size)
    }

    @Test
    fun callsFromManyThreadsLeaveOneAttemptOrNone() {
        val go = CountDownLatch(1)
        val callers =
            List(4) { n ->
                kotlin.concurrent.thread {
                    go.await()
                    repeat(25) { if ((it + n) % 2 == 0) rig.pairing.open() else rig.pairing.leave() }
                }
            }
        go.countDown()
        callers.forEach { it.join() }
        rig.assertPairsAgain()
    }
}

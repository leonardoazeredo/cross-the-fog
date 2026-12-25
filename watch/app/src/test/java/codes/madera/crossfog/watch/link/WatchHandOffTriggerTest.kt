package codes.madera.crossfog.watch.link

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** When an attempt starts, and when another follows. The rig's steps count them: each asks for the network once. */
class WatchHandOffTriggerTest {
    @get:Rule val tmp: TemporaryFolder = TemporaryFolder()

    private val phone = TestPhone()
    private val rig by lazy { HandOffRig(tmp.newFolder()).also { it.address = phone.address } }
    private val clock get() = rig.clock as ManualClock
    private val attempts get() = rig.count("+net")

    @After
    fun after() {
        try {
            rig.close()
        } finally {
            phone.close()
        }
    }

    /** An attempt that met the phone, or did not. */
    private fun attempt(ready: Boolean) {
        rig.hasWifi = ready
        rig.handOff.walkSaved()
        if (ready) {
            rig.awaitStep("ready")
            phone.hangUp()
        }
        rig.awaitIdle()
    }

    private fun assertAppOpens(
        what: String,
        starts: Boolean,
    ) {
        rig.hasWifi = false
        val before = attempts
        rig.handOff.appOpened()
        rig.awaitIdle()
        assertEquals(what, if (starts) 1 else 0, attempts - before)
    }

    // The waits.

    @Test
    fun theAppStartsTheFirstAttempt() = assertAppOpens("none has run", true)

    @Test
    fun afterAnAttemptThatMetThePhoneTheAppWaitsAMinute() {
        attempt(ready = true)
        clock.move(59_999)
        assertAppOpens("a moment too soon", false)
        clock.move(1)
        assertAppOpens("a minute after", true)
    }

    @Test
    fun afterAnAttemptWithNoWifiTheAppWaitsFiveMinutes() {
        attempt(ready = false)
        clock.move(5 * 60_000 - 1)
        assertAppOpens("a moment too soon", false)
        clock.move(1)
        assertAppOpens("five minutes after", true)
    }

    /** They are the old phone's, and the new one is asked for at once. */
    @Test
    fun anotherPhoneWaitsForNeither() {
        for (ready in listOf(true, false)) {
            attempt(ready)
            assertAppOpens("the same phone", false)
            rig.handOff.forgetPhone()
            rig.awaitIdle()
            assertAppOpens("another phone", true)
            clock.move(5 * 60_000)
        }
    }

    /** The old phone's attempt sets the wait as it ends, which is after the call. */
    @Test
    fun anotherPhoneDoesNotWaitAfterAnAttemptThatWasStillEndingEither() {
        rig.hasWifi = false
        val gate = rig.holdAt("-wake")
        rig.handOff.walkSaved()
        gate.awaitArrival("the release of the wake lock")
        rig.handOff.forgetPhone()
        rig.handOff.appOpened()
        gate.open()
        rig.awaitIdle()
        assertEquals(2, attempts)
    }

    @Test
    fun aSavedWalkWaitsForNeither() {
        attempt(ready = false)
        attempt(ready = true)
        attempt(ready = false)
        assertEquals(3, attempts)
    }

    @Test
    fun anAttemptThatFoundNoPairingDoesNotCount() {
        val pin = rig.link.pins.get()!!
        rig.link.pins.clear()
        assertAppOpens("not paired", false)
        rig.link.pins.put(pin)
        assertAppOpens("paired since", true)
    }

    @Test
    fun theAppDoesNothingDuringARecordingAndASavedWalkDoes() {
        rig.isRecording = true
        assertAppOpens("a recording runs", false)
        attempt(ready = false)
        assertEquals(1, attempts)
    }

    @Test
    fun aRecordingThatCannotBeAskedForStartsNothing() {
        rig.at["recording?"] = { throw IllegalStateException() }
        assertAppOpens("nobody knows", false)
        rig.at.clear()
        assertAppOpens("no recording", true)
    }

    /** The first look fails with a note left behind it. */
    @Test
    fun aWalkSavedDuringALookThatThrowsStartsAnAttempt() {
        val gate = rig.gate()
        rig.at["recording?"] = {
            gate.hold()
            error("nobody knows")
        }
        rig.handOff.appOpened()
        gate.awaitArrival("the look")
        rig.hasWifi = false
        rig.handOff.walkSaved()
        gate.open()
        rig.awaitIdle()
        assertEquals(1, attempts)
    }

    // A trigger during an attempt.

    /** From the first step to the one before the session: the walk goes out in the session this attempt gets to. */
    @Test
    fun aWalkSavedBeforeTheSessionGoesOutInIt() =
        assertAWalkSavedAtGoesOut("key?", "load", "+wake", "+net", "await", "get", "dial", "start", "before ready")

    /** With no last address. The session runs already at the last three. */
    @Test
    fun aWalkSavedOnTheWayOverDiscoveryGoesOutInTheSameAttempt() =
        assertAWalkSavedAtGoesOut("+multi", "+disc", "next", "dial", "-disc", "-multi", "put") {
            rig.address = null
            rig.found += phone.address
        }

    private fun assertAWalkSavedAtGoesOut(
        vararg steps: String,
        prepare: () -> Unit = {},
    ) {
        for ((n, step) in steps.withIndex()) {
            prepare()
            val gate = rig.holdAt(step)
            rig.handOff.walkSaved()
            gate.awaitArrival(step)
            rig.walk(ID_A)
            rig.handOff.walkSaved()
            gate.open()
            eventually("the walk saved at $step") { ID_A in phone.stored }
            eventually("its confirmation") { rig.link.outbox.queuedCount() == 0 }
            phone.hangUp()
            rig.awaitIdle()
            assertEquals("no attempt follows for an empty queue", n + 1, attempts)
            phone.stored.clear()
        }
    }

    @Test
    fun aWalkSavedInTheSessionGoesOutInIt() {
        rig.handOff.walkSaved()
        rig.awaitStep("ready")
        rig.walk(ID_A)
        rig.handOff.walkSaved()
        eventually("the walk at the phone") { ID_A in phone.stored }
        eventually("its confirmation") { rig.link.outbox.queuedCount() == 0 }
        phone.hangUp()
        rig.awaitIdle()
        assertEquals(1, attempts)
    }

    /** Whichever trigger is left there. */
    private fun assertOneMoreFollows(trigger: () -> Unit) {
        val gate = rig.gate()
        phone.beforeEnd = {
            phone.beforeEnd = {}
            gate.hold()
        }
        rig.handOff.walkSaved()
        rig.awaitStep("ready")
        phone.hangUp()
        rig.awaitStep("closed")
        gate.awaitArrival("the phone's end of its output")
        rig.walk(ID_A)
        trigger()
        gate.open()
        eventually("the walk at the phone") { ID_A in phone.stored }
        assertEquals(2, attempts)
        phone.hangUp()
        rig.awaitIdle()
        assertEquals("and no third", 2, attempts)
    }

    @Test
    fun aWalkSavedBetweenClosedWithAndTheEndGoesOutInOneMore() = assertOneMoreFollows { rig.handOff.walkSaved() }

    @Test
    fun theAppOpenedBetweenClosedWithAndTheEndDoesTheSame() = assertOneMoreFollows { rig.handOff.appOpened() }

    @Test
    fun aWalkSavedAsThePartsAreGivenBackGoesOutInOneMore() {
        val gate = rig.holdAt("-wake")
        rig.handOff.walkSaved()
        rig.awaitStep("ready")
        phone.hangUp()
        gate.awaitArrival("the release of the wake lock")
        rig.walk(ID_A)
        rig.handOff.walkSaved()
        gate.open()
        eventually("the walk at the phone") { ID_A in phone.stored }
        phone.hangUp()
        rig.awaitIdle()
        assertEquals(2, attempts)
    }

    /** While the thread looks at the queue for the one before it, it is neither in an attempt nor gone. */
    @Test
    fun aWalkSavedDuringTheLookAtTheQueueIsNotLost() {
        rig.unreadable = true
        rig.handOff.walkSaved()
        rig.awaitStep("ready")
        val gate = rig.holdAt("-wake")
        phone.hangUp()
        // Set once the session is over, or the hold could catch a read of the session's.
        gate.awaitArrival("the release of the wake lock")
        rig.walk(ID_A)
        rig.handOff.appOpened()
        val look = rig.holdAt("read")
        gate.open()
        look.awaitArrival("the look at the queue")
        rig.handOff.walkSaved()
        look.open()
        rig.awaitStep("ready", 2)
        phone.hangUp()
        rig.awaitIdle()
        assertEquals(2, attempts)
    }

    @Test
    fun aWalkSavedInASessionWhoseNetworkIsLostGoesOutInOneMore() {
        val gate = rig.gate()
        phone.onStore = { gate.hold() }
        rig.walk(ID_A)
        rig.handOff.walkSaved()
        gate.awaitArrival("the walk at the phone")
        rig.handOff.walkSaved()
        rig.requests.single().onLost()
        gate.open()
        eventually("the confirmation in the second session") { rig.link.outbox.queuedCount() == 0 }
        phone.hangUp()
        rig.awaitIdle()
        assertEquals(2, attempts)
    }

    @Test
    fun aWalkThatAlwaysFailsGetsOneMoreForEachTriggerAndNoLoop() {
        rig.walk(ID_A)
        phone.onStore = {
            // One more trigger in the first session only.
            if (attempts == 1) rig.handOff.walkSaved()
            error("the phone cannot store it")
        }
        rig.handOff.walkSaved()
        rig.awaitIdle()
        assertEquals(2, attempts)
        assertTrue(rig.isQueued(ID_A))
        assertTrue("the ledger heard of both ends", rig.ledgerTexts.last().contains("$ID_A 0 2 0"))
    }

    @Test
    fun noneFollowsAnAttemptThatDidNotMeetThePhone() {
        rig.hasWifi = false
        rig.walk(ID_A)
        val gate = rig.holdAt("await")
        rig.handOff.walkSaved()
        gate.awaitArrival("the wait for the network")
        rig.handOff.walkSaved()
        gate.open()
        rig.awaitIdle()
        assertEquals(1, attempts)
    }

    /** The opening alone would have to wait, and the thread takes the two as one. */
    @Test
    fun aWalkSavedRightAfterAnOpeningIsTriedWithinAWaitToo() =
        listOf("the walk last", "the opening last").forEach { order ->
            attempt(ready = false)
            val before = attempts
            val calls = listOf({ rig.handOff.appOpened() }, { rig.handOff.walkSaved() })
            val (first, second) = if (order == "the walk last") calls else calls.reversed()
            val gate = rig.holdAt("thread")
            val starting = thread { first() }
            gate.awaitArrival("the start of the thread")
            second()
            gate.open()
            starting.join()
            rig.awaitIdle()
            assertEquals(order, 1, attempts - before)
        }

    /** The lost network has not made the walk's note one for a new attempt. */
    @Test
    fun noneFollowsAnAttemptWhoseNetworkWasLostBeforeTheWalkWasSaved() {
        rig.address = null
        rig.walk(ID_A)
        val gate = rig.holdAt("next")
        rig.handOff.walkSaved()
        gate.awaitArrival("the search")
        rig.requests.single().onLost()
        rig.handOff.walkSaved()
        gate.open()
        rig.awaitIdle()
        assertEquals(1, attempts)
    }

    /**
     * The app's trigger would otherwise get an attempt a moment after the last one, for a walk that no session can
     * send.
     */
    @Test
    fun aQueuedFileThatCannotBeReadDoesNotShortenAWait() {
        rig.unreadable = true
        rig.walk(ID_A)
        rig.handOff.walkSaved()
        rig.awaitStep("ready")
        rig.handOff.appOpened()
        phone.hangUp()
        rig.awaitIdle()
        assertEquals(1, attempts)
        clock.move(59_999)
        assertAppOpens("a moment too soon", false)
    }

    /**
     * An opening looks for the phone with an empty queue too, for the routes it may have. A walk that no session can
     * send asks for nothing beyond that, neither Wi-Fi nor a dial.
     */
    @Test
    fun aDamagedWalkAloneStartsNoLookForThePhone() {
        rig.walk(ID_A)
        val file = tmp.root.walk().single { it.name == "$ID_A.json" }
        file.writeBytes(file.readBytes().copyOf(20))
        rig.handOff.appOpened()
        rig.awaitStep("ready")
        rig.handOff.walkSaved()
        rig.handOff.appOpened()
        phone.hangUp()
        rig.awaitIdle()
        clock.move(59_999)
        rig.handOff.appOpened()
        rig.awaitIdle()
        assertEquals("asked for Wi-Fi", 1, rig.requests.size)
        assertEquals("dialled", 1, rig.dialled.size)
        assertTrue("no longer queued", file.isFile)
    }

    // After a stop.

    @Test
    fun aStopDuringTheLookAtTheQueueLeavesNoAttempt() {
        rig.handOff.walkSaved()
        rig.awaitStep("ready")
        val gate = rig.holdAt("-wake")
        phone.hangUp()
        gate.awaitArrival("the release of the wake lock")
        rig.walk(ID_A)
        rig.handOff.walkSaved()
        val look = rig.holdAt("read")
        gate.open()
        look.awaitArrival("the look at the queue")
        rig.handOff.stop()
        look.open()
        rig.awaitIdle()
        assertEquals(1, attempts)
        assertTrue(rig.isQueued(ID_A))
    }

    @Test
    fun aWalkSavedInASessionThatIsStoppedAsksForNoOtherAttempt() {
        val gate = rig.gate()
        phone.onStore = { gate.hold() }
        rig.walk(ID_A)
        rig.handOff.walkSaved()
        gate.awaitArrival("the walk at the phone")
        rig.walk(ID_B)
        rig.handOff.walkSaved()
        rig.handOff.stop()
        gate.open()
        rig.awaitIdle()
        assertEquals(1, attempts)
        assertEquals(2, rig.link.outbox.queuedCount())
        phone.onStore = {}
        rig.assertServes(phone, ID_C)
    }

    /**
     * Also when the stopped one had not met the phone: the stop has forgotten what came before it, not what comes
     * after.
     */
    @Test
    fun aWalkSavedAfterTheStopAndBeforeTheEndStartsAnAttemptAsUsual() {
        val gate = rig.holdAt("-wake")
        rig.hasWifi = false
        rig.handOff.walkSaved()
        gate.awaitArrival("the release of the wake lock")
        rig.handOff.stop()
        rig.hasWifi = true
        rig.walk(ID_A)
        rig.handOff.walkSaved()
        gate.open()
        eventually("the walk at the phone") { ID_A in phone.stored }
        phone.hangUp()
        rig.awaitIdle()
    }

    // The triggers themselves.

    @Test
    fun aTriggerReturnsWhileTheOutboxIsHeld() {
        val done = CountDownLatch(1)
        val gate = rig.gate()
        val holder = thread { synchronized(rig.link.outbox) { gate.hold() } }
        gate.awaitArrival("the hold of the outbox")
        // The address is forgotten below.
        rig.found += phone.address
        val triggers =
            thread {
                rig.handOff.walkSaved()
                rig.handOff.appOpened()
                rig.handOff.stop()
                rig.handOff.paired()
                rig.handOff.forgetPhone()
                rig.handOff.left()
                rig.handOff.walkSaved()
                rig.handOff.appOpened()
                done.countDown()
            }
        assertTrue("the triggers wait", done.await(10, TimeUnit.SECONDS))
        gate.open()
        holder.join()
        triggers.join()
        rig.awaitStep("ready")
        phone.hangUp()
    }

    @Test
    fun aThreadThatCannotStartLeavesTheTriggerForTheNextOne() {
        rig.at["thread"] = { throw OutOfMemoryError() }
        attemptThatCannotStart()
        assertEquals(listOf("hand-off: OutOfMemoryError"), rig.logged.toList())
        rig.at.clear()
        rig.isRecording = true
        rig.walk(ID_A)
        // The app alone would start nothing now.
        rig.handOff.appOpened()
        eventually("the walk at the phone") { ID_A in phone.stored }
        phone.hangUp()
        rig.awaitIdle()
    }

    private fun attemptThatCannotStart() {
        rig.handOff.walkSaved()
        assertEquals(0, attempts)
    }
}

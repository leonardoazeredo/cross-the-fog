package codes.madera.crossfog.watch.link

import codes.madera.crossfog.link.CloseReason
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.net.InetSocketAddress
import java.util.Random
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread

/** An attempt runs only while the app is in front, and what comes of it when the app is left, opened or paired anew. */
class WatchHandOffFrontTest {
    @get:Rule internal val both = HandOffRule()

    private val rig get() = both.rig
    private val phone get() = both.phone
    private val clock get() = rig.clock as ManualClock
    private val attempts get() = rig.count("+net")

    private fun assertOpeningTries(
        what: String,
        tries: Boolean,
    ) {
        val before = attempts
        rig.handOff.appOpened()
        rig.awaitIdle()
        assertEquals(what, if (tries) 1 else 0, attempts - before)
    }

    /** Three misses, so that openings are not tried for five minutes. Then the phone is there again. */
    private fun missThreeTimes() {
        for (wait in listOf(0L, 15_000L, 60_000L)) {
            clock.move(wait)
            assertOpeningTries("after a wait of $wait ms", true)
        }
        assertOpeningTries("within the wait", false)
        rig.address = phone.address
    }

    private fun awaitWalk(id: String) {
        eventually("the walk at the phone") { id in phone.stored }
        phone.hangUp()
        rig.awaitIdle()
    }

    // With the app away.

    @Test
    fun beforeTheFirstOpeningNothingIsTried() {
        both.renew(inFront = false)
        rig.handOff.walkSaved()
        rig.handOff.paired()
        rig.awaitIdle()
        assertEquals(emptyList<String>(), rig.steps.toList())
        assertOpeningTries("the first opening", true)
    }

    @Test
    fun aWalkSavedAndAPairingWithTheAppAwayAreTriedAtTheNextOpeningWithinAWaitToo() =
        both.forEach(listOf("walk", "pairing")) { what ->
            missThreeTimes()
            rig.handOff.left()
            rig.walk(ID_A)
            if (what == "walk") rig.handOff.walkSaved() else rig.handOff.paired()
            rig.awaitIdle()
            assertEquals("none with the app away", 3, attempts)
            rig.handOff.appOpened()
            awaitWalk(ID_A)
            assertEquals(4, attempts)
            assertOpeningTries("it was tried once", false)
        }

    /** The opening does not start one during a recording, and the walk is not forgotten by it. */
    @Test
    fun anOwedWalkWaitsForTheFirstOpeningAfterARecording() {
        missThreeTimes()
        rig.handOff.left()
        rig.walk(ID_A)
        rig.handOff.walkSaved()
        rig.isRecording = true
        assertOpeningTries("a recording runs", false)
        rig.isRecording = false
        rig.handOff.appOpened()
        awaitWalk(ID_A)
    }

    @Test
    fun aStopAndAnotherPhoneForgetWhatIsOwed() =
        both.forEach(listOf("stop", "forget")) { end ->
            missThreeTimes()
            rig.handOff.left()
            rig.handOff.walkSaved()
            if (end == "stop") {
                rig.handOff.stop()
            } else {
                rig.handOff.forgetPhone()
                rig.awaitIdle()
                // One attempt more, or there is no wait that could show it.
                assertOpeningTries("another phone", true)
            }
            assertOpeningTries("within the wait", false)
        }

    /** The next one leaves a note of its own. */
    @Test
    fun anOpeningThatIsOverBeforeItsAttemptBeganIsNotOwed() {
        rig.address = phone.address
        val gate = rig.gate()
        phone.beforeEnd = {
            phone.beforeEnd = {}
            gate.hold()
        }
        rig.handOff.walkSaved()
        rig.awaitStep("ready")
        phone.hangUp()
        rig.awaitStep("closed")
        rig.walk(ID_A)
        rig.handOff.appOpened()
        rig.handOff.left()
        gate.open()
        rig.awaitIdle()
        assertEquals("none with the app away", 1, attempts)
        assertOpeningTries("a minute has not gone by", false)
        clock.move(60_000)
        rig.handOff.appOpened()
        awaitWalk(ID_A)
    }

    // Leaving, step by step.

    /** The thread's start and the look for a recording are before the attempt begins. */
    private val stepsBefore = listOf("thread", "recording?")
    private val stepsWithoutASession =
        listOf("link", "key?", "load", "+wake", "+net", "await", "get", "+multi", "+disc", "next") +
            listOf("socket", "dial", "streams", "session", "start", "pin", "before ready")

    @Test
    fun leavingAtAnyStepBeforeTheSessionIsReadyEndsTheAttempt() =
        both.forEach(stepsBefore + stepsWithoutASession) { step ->
            rig.found += phone.address
            rig.walk(ID_A)
            val gate = rig.holdAt(step)
            // The start of the thread is on the thread of the call.
            val opening = thread { rig.handOff.appOpened() }
            gate.awaitArrival(step)
            // It returns while the attempt is held.
            rig.handOff.left()
            val before = rig.steps.size
            gate.open()
            opening.join()
            rig.awaitIdle()
            val after = rig.steps.drop(before).filter { it.startsWith("+") || it in listOf("await", "next", "dial") }
            assertEquals("taken or waited for", emptyList<String>(), after)
            assertEquals("walks read", 0, rig.count("read"))
            assertEquals("addresses stored", 0, rig.stored.size)
            val line = if (step in stepsBefore) emptyList() else listOf("hand-off: left")
            assertEquals(line, rig.loggedByHandOff)
            assertEquals(emptyList<String>(), phone.stored.toList())
            assertTrue(rig.isQueued(ID_A))
        }

    @Test
    fun aSessionThatIsReadyOutlastsTheAppAndTakesWhatIsSavedMeanwhile() =
        both.forEach(listOf("-disc", "ready", "read")) { step ->
            rig.found += phone.address
            rig.walk(ID_A)
            val gate = rig.holdAt(step)
            rig.handOff.walkSaved()
            gate.awaitArrival(step)
            rig.handOff.left()
            gate.open()
            eventually("the walk at the phone") { ID_A in phone.stored }
            rig.walk(ID_B)
            rig.handOff.walkSaved()
            eventually("its confirmation") { rig.link.outbox.queuedCount() == 0 }
            awaitWalk(ID_B)
            assertEquals(listOf("hand-off: closed PEER_CLOSED"), rig.loggedByHandOff)
            assertTrue("the address of a phone that answered", rig.stored.toList() == listOf(phone.address))
            assertOpeningTries("nothing is owed, as the walk went out", false)
        }

    @Test
    fun aWalkTheLastSessionDidNotTakeAnyMoreIsOwed() {
        rig.address = phone.address
        val gate = rig.gate()
        phone.beforeEnd = {
            phone.beforeEnd = {}
            gate.hold()
        }
        rig.handOff.walkSaved()
        rig.awaitStep("ready")
        rig.handOff.left()
        phone.hangUp()
        rig.awaitStep("closed")
        rig.walk(ID_A)
        rig.handOff.walkSaved()
        gate.open()
        rig.awaitIdle()
        assertEquals("none with the app away", 1, attempts)
        rig.handOff.appOpened()
        awaitWalk(ID_A)
        assertEquals(2, attempts)
    }

    // A walk around the moment of leaving.

    @Test
    fun aWalkWhoseAttemptHasNotBegunIsOwed() {
        missThreeTimes()
        rig.walk(ID_A)
        val gate = rig.holdAt("thread")
        val saving = thread { rig.handOff.walkSaved() }
        gate.awaitArrival("the start of the thread")
        rig.handOff.left()
        gate.open()
        saving.join()
        rig.awaitIdle()
        assertEquals(3, attempts)
        rig.handOff.appOpened()
        awaitWalk(ID_A)
    }

    @Test
    fun aWalkWhoseAttemptHasNotBegunIsTriedWhenTheAppIsBackBeforeThat() {
        missThreeTimes()
        rig.walk(ID_A)
        val gate = rig.holdAt("thread")
        val saving = thread { rig.handOff.walkSaved() }
        gate.awaitArrival("the start of the thread")
        rig.handOff.left()
        rig.handOff.appOpened()
        gate.open()
        saving.join()
        awaitWalk(ID_A)
        assertEquals(4, attempts)
    }

    /** The attempt before has met the phone and is over, and the one for this walk has not begun. */
    @Test
    fun aWalkIsOwedWhenTheAppIsLeftDuringTheLookAtTheQueue() {
        rig.address = phone.address
        rig.handOff.walkSaved()
        rig.awaitStep("ready")
        val release = rig.holdAt("-wake")
        phone.hangUp()
        release.awaitArrival("the release of the wake lock")
        rig.walk(ID_A)
        rig.handOff.walkSaved()
        val look = rig.holdAt("read")
        release.open()
        look.awaitArrival("the look at the queue")
        rig.handOff.left()
        look.open()
        rig.awaitIdle()
        assertEquals("none with the app away", 1, attempts)
        rig.handOff.appOpened()
        awaitWalk(ID_A)
        assertEquals(2, attempts)
    }

    /** It waits for the next trigger, like any walk saved during an attempt that never meets the phone. */
    @Test
    fun aWalkSavedDuringTheAttemptThatLeavingEndsIsNotOwed() {
        val gate = rig.holdAt("next")
        rig.handOff.appOpened()
        gate.awaitArrival("the search")
        rig.walk(ID_A)
        rig.handOff.walkSaved()
        rig.handOff.left()
        gate.open()
        rig.awaitIdle()
        assertOpeningTries("right after", false)
        clock.move(15_000)
        assertOpeningTries("after the wait", true)
    }

    /** Whether the app is back before or after the end of the attempt that leaving has cut. */
    @Test
    fun aWalkSavedWhileTheAttemptThatLeavingEndedGivesBackIsOwed() =
        both.forEach(listOf("before", "after")) { back ->
            val search = rig.holdAt("next")
            rig.handOff.appOpened()
            search.awaitArrival("the search")
            rig.handOff.left()
            val release = rig.holdAt("-wake")
            search.open()
            release.awaitArrival("the release of the wake lock")
            rig.address = phone.address
            rig.walk(ID_A)
            rig.handOff.walkSaved()
            if (back == "before") rig.handOff.appOpened()
            release.open()
            if (back == "after") {
                rig.awaitIdle()
                assertEquals("none with the app away", 1, attempts)
                rig.handOff.appOpened()
            }
            awaitWalk(ID_A)
            assertEquals(2, attempts)
        }

    // Opened twice.

    @Test
    fun aSecondOpeningDuringAnAttemptGivesNoOther() =
        both.forEach(listOf("thread", "recording?", "await", "next", "-wake")) { step ->
            val gate = rig.holdAt(step)
            val opening = thread { rig.handOff.appOpened() }
            gate.awaitArrival(step)
            rig.handOff.appOpened()
            gate.open()
            opening.join()
            rig.awaitIdle()
            assertEquals(1, attempts)
        }

    // A pairing.

    private val old = InetSocketAddress(LOOPBACK, 11)

    /** The old address refuses, so the attempt searches when the pairing comes. */
    private fun search(): Gate {
        rig.address = old
        rig.refusing += old
        val gate = rig.holdAt("next")
        rig.handOff.appOpened()
        gate.awaitArrival("the search")
        return gate
    }

    @Test
    fun aPairingEndsAnAttemptWithoutASessionAndStartsOne() =
        both.forEach(stepsBefore + stepsWithoutASession) { step ->
            rig.found += phone.address
            val gate = rig.holdAt(step)
            val opening = thread { rig.handOff.appOpened() }
            gate.awaitArrival(step)
            rig.walk(ID_A)
            rig.handOff.paired()
            // The first may have been given it already.
            rig.address = phone.address
            gate.open()
            opening.join()
            awaitWalk(ID_A)
            val lines = listOf("hand-off: stopped").takeUnless { step in stepsBefore }.orEmpty()
            assertEquals(lines + "hand-off: closed PEER_CLOSED", rig.loggedByHandOff)
        }

    @Test
    fun aPairingWithAnotherPhoneDuringASearchDoesNotDialTheOldOnesAddress() {
        val gate = search()
        // The attempt that is held takes one along as it ends.
        rig.found += listOf(phone.address, phone.address)
        rig.walk(ID_A)
        val before = rig.dialled.size
        rig.handOff.forgetPhone()
        rig.handOff.paired()
        gate.open()
        awaitWalk(ID_A)
        assertEquals("one new attempt", 2, attempts)
        assertTrue("one dial, of the new phone", rig.dialled.drop(before) == listOf(phone.address))
        assertTrue("the new phone's address is stored", rig.address == phone.address)
    }

    @Test
    fun aPairingRightAfterThePhoneWasForgottenGivesOneAttemptWithoutTheOldAddress() {
        missThreeTimes()
        rig.address = old
        rig.found += phone.address
        rig.walk(ID_A)
        rig.handOff.forgetPhone()
        rig.handOff.paired()
        awaitWalk(ID_A)
        assertEquals("one new attempt", 4, attempts)
        assertTrue("one dial, of the new phone", rig.dialled.toList() == listOf(phone.address))
    }

    @Test
    fun aPairingIsTriedWithinAWaitAndDuringARecording() {
        missThreeTimes()
        rig.isRecording = true
        rig.walk(ID_A)
        rig.handOff.paired()
        awaitWalk(ID_A)
        assertEquals(4, attempts)
    }

    /** The phone was met with the pairing before, and a pairing is always tried for. */
    @Test
    fun aPairingDuringAReadySessionLetsItGoOnAndOneMoreFollows() {
        rig.address = phone.address
        rig.handOff.walkSaved()
        rig.awaitStep("ready")
        rig.handOff.paired()
        rig.walk(ID_A)
        rig.handOff.walkSaved()
        eventually("the walk at the phone") { ID_A in phone.stored }
        assertEquals(1, attempts)
        phone.hangUp()
        rig.awaitStep("ready", 2)
        phone.hangUp()
        rig.awaitIdle()
        assertEquals("and no third", 2, attempts)
        assertEquals(List(2) { "hand-off: closed PEER_CLOSED" }, rig.loggedByHandOff)
    }

    /** It ends the first attempt, and the app is left before the second begins. */
    @Test
    fun aPairingIsOwedWhenTheAppIsLeftBeforeItsAttemptBegins() {
        missThreeTimes()
        rig.address = null
        val gate = rig.holdAt("next")
        rig.handOff.walkSaved()
        gate.awaitArrival("the search")
        rig.handOff.paired()
        rig.handOff.left()
        gate.open()
        rig.awaitIdle()
        assertEquals("none with the app away", 4, attempts)
        assertEquals("hand-off: stopped", rig.loggedByHandOff.last())
        assertOpeningTries("within the wait", true)
    }

    // What the screen is told.

    @Test
    fun theAppIsSaidToLookForThePhoneFromThePairingToTheReadySession() {
        val looks = CopyOnWriteArrayList<Pair<String, Boolean>>()
        val steps =
            listOf("recording?", "link", "key?", "load", "+net", "await", "next", "dial", "before ready", "ready")
        for (step in steps + "-wake") rig.at[step] = { looks += step to (rig.handOff.look.value != null) }
        rig.found += phone.address
        rig.handOff.appOpened()
        rig.awaitStep("ready")
        assertNull(rig.handOff.look.value)
        phone.hangUp()
        rig.awaitIdle()
        val expected = steps.map { it to (it !in listOf("recording?", "link", "key?", "ready")) } + ("-wake" to false)
        assertEquals(expected, looks.toList())
    }

    @Test
    fun aWatchWhoseKeyIsNotThereIsNotSaidToLookForThePhone() {
        val values = CopyOnWriteArrayList<Boolean>()
        rig.hasKey = false
        rig.at["key?"] = { values += rig.handOff.look.value != null }
        rig.handOff.walkSaved()
        rig.awaitIdle()
        assertFalse(values.any { it } || rig.handOff.look.value != null)
        assertEquals(0, rig.count("load"))
    }

    /** Whoever keeps the screen on for a look may see nothing of what was between the two. */
    @Test
    fun anAttemptRightAfterAnotherIsALookOfItsOwn() {
        val looks = CopyOnWriteArrayList<Int?>()
        rig.at["await"] = {
            looks += rig.handOff.look.value
            if (looks.size == 1) rig.handOff.paired()
        }
        rig.handOff.walkSaved()
        rig.awaitIdle()
        assertEquals(2, looks.size)
        assertNotEquals(looks[0], looks[1])
    }

    // All of it at once.

    /**
     * In whatever order the calls come, [HandOffRig.close] finds no two attempts at a time and nothing left over, and
     * every walk is at the phone in the end.
     */
    @Test
    fun callsFromManyThreadsLeaveNothingBehindAndLoseNoWalk() =
        both.forEach(0L until 20L) { round ->
            repeat(200) { rig.found += phone.address }
            val saved = CopyOnWriteArrayList<String>()
            val calls =
                listOf<() -> Unit>(
                    { rig.handOff.appOpened() },
                    { rig.handOff.left() },
                    { rig.handOff.paired() },
                    { rig.handOff.forgetPhone() },
                    { rig.handOff.stop() },
                    { rig.requests.lastOrNull()?.let { it.onLost() } },
                    {
                        saved += rig.link.outbox.add("<gpx/>".toByteArray(), "1")
                        rig.handOff.walkSaved()
                    },
                )
            // Each thread its own order, the same in every run.
            val callers =
                (1L..3L).map { caller ->
                    thread {
                        val random = Random(10 * round + caller)
                        repeat(60) {
                            calls[random.nextInt(calls.size)]()
                            if (random.nextInt(4) == 0) Thread.yield()
                        }
                    }
                }
            callers.forEach { it.join() }
            rig.handOff.stop()
            rig.awaitIdle()
            rig.address = phone.address
            rig.handOff.appOpened()
            // One more, so that it is this session that empties the queue.
            saved += rig.link.outbox.add("<gpx/>".toByteArray(), "1")
            rig.handOff.walkSaved()
            eventually("the end of the queue") { rig.link.outbox.queuedCount() == 0 }
            phone.hangUp()
            rig.awaitIdle()
            assertEquals("none was set aside", 0, rig.link.outbox.asideCount())
            assertEquals("walks that are not at the phone", 0, saved.count { it !in phone.stored })
            assertTrue("the last session ended by itself", rig.reasons.last().reason != CloseReason.LOCAL)
        }
}

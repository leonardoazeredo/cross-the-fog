package codes.madera.crossfog.watch.link

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/** A real pairing, the recorder's hook and a real hand-off over the same files, joined by what joins them in the app. */
class WatchHandOffBesidePairingTest {
    @get:Rule val tmp: TemporaryFolder = TemporaryFolder()

    private class Scene(
        val old: TestPhone,
        val next: TestPhone,
        val hands: HandOffRig,
        val join: HandOffJoin,
        val pairing: PairingRig,
        private val awaitToldTwice: () -> Unit,
    ) {
        /** What discovery finds from then on is the new phone. An attempt that is held can take one along as it ends. */
        fun pairNext() {
            hands.found += List(2) { next.address }
            pairing.phone(pairing.openToCode().scanned(), HandOffKeys.other).assertPairs()
            pairing.awaitState(PairingState.Paired)
            pairing.awaitIdle()
            awaitToldTwice()
        }

        fun assertTheNextOneGetsTheWalk() {
            eventually("the walk at the new phone") { ID_A in next.stored }
            next.hangUp()
            hands.awaitIdle()
            assertEquals("walks at the old phone", 0, old.stored.size)
        }
    }

    private fun <T> forEach(
        cases: Iterable<T>,
        test: Scene.(T) -> Unit,
    ) = cases.forEach { case ->
        val dir = tmp.newFolder()
        val joinThread = Executors.newSingleThreadExecutor()
        val scope = CoroutineScope(joinThread.asCoroutineDispatcher())
        val asks = AtomicInteger()
        // That the phone is another, then that it is paired, which comes on the join's own thread and maybe late. The
        // hand-off is asked for before it is told, so the wait is for the end of that step too.
        val awaitToldTwice = {
            eventually("what the pairing tells the hand-off") { asks.get() == 2 }
            CountDownLatch(1).also { joinThread.execute(it::countDown) }.within("the end of that step")
        }
        try {
            TestPhone().use { old ->
                TestPhone(HandOffKeys.other).use { next ->
                    HandOffRig(dir).use { hands ->
                        val join = HandOffJoin(scope) { hands.handOff.also { asks.incrementAndGet() } }
                        PairingRig(dir, joined = join::pairing).use { pairing ->
                            Scene(old, next, hands, join, pairing, awaitToldTwice).test(case)
                        }
                    }
                }
            }
        } catch (e: Throwable) {
            throw AssertionError("$case: ${e.message}", e)
        } finally {
            scope.cancel()
            joinThread.shutdown()
        }
    }

    /** Wherever the attempt for the old phone is when another one has been paired, in a ready session too. */
    @Test
    fun onceAnotherPhoneIsPairedTheOldOneIsNotDialledAndGetsNoWalk() =
        forEach(listOf(NOTHING, AWAY) + STEPS) { before ->
            hands.address = old.address
            hands.walk(ID_A)
            val gate = if (before in STEPS) hands.holdAt(before) else null
            if (before == AWAY) hands.handOff.left()
            if (before != NOTHING) hands.handOff.walkSaved()
            gate?.awaitArrival(before)
            val dials = hands.dialled.size
            pairNext()
            gate?.open()
            if (before == AWAY) {
                hands.awaitIdle()
                assertEquals("none with the app away", 0, hands.count("+net"))
                assertTrue("the old address is still there", hands.address == null)
                hands.handOff.appOpened()
            }
            assertTheNextOneGetsTheWalk()
            assertTrue("one dial, of the new phone", hands.dialled.drop(dials) == listOf(next.address))
            assertTrue("the new phone's address is stored", hands.address == next.address)
        }

    @Test
    fun aNewPairingEndsARunningSessionAtOnceAndTheWalkGoesToTheNewPhone() {
        val endings =
            mapOf<String, HandOffRig.() -> Unit>(
                "nothing before" to {},
                "a stop before" to { handOff.stop() },
                "a lost network before" to { requests.last().onLost() },
            )
        forEach(endings.keys) { before ->
            val oldGoesOn = hands.stopHalfway(old, ID_A)
            endings.getValue(before)(hands)
            val toOld = hands.sockets.single()
            assertFalse("too early", toOld.isClosed)
            pairNext()
            // While the old phone still reads nothing.
            assertTheNextOneGetsTheWalk()
            assertTrue("a reset", toOld.wasReset)
            // A reset can get lost, and then the old phone waits on, so its own end says nothing here.
            assertTrue("no longer halfway", toOld.written.get() < LONG_WALK)
            oldGoesOn.open()
            old.hangUp()
        }
    }

    @Test
    fun aPairingStartsAnAttempt() =
        forEach(listOf("a walk that waits")) {
            hands.walk(ID_A)
            pairNext()
            assertTheNextOneGetsTheWalk()
        }

    @Test
    fun aWalkTheRecorderSavesStartsAnAttempt() =
        forEach(listOf("a phone that is paired")) {
            hands.address = old.address
            val gpx = "<gpx/>".toByteArray()
            val walks = UnqueuedWalks({ pairing.linkDir }, {}, { gpx }, {})
            val hook = join.recordingHook { onQueued -> RecordingOutboxHook(walks, { hands.link.outbox }, "1", onQueued, {}) }
            assertTrue(hook.onSaved("a.gpx", gpx, null))
            eventually("the walk at the phone") { old.stored.size == 1 }
            old.hangUp()
            hands.awaitIdle()
        }

    private companion object {
        const val NOTHING = "no attempt"
        const val AWAY = "one that is owed"
        val STEPS = listOf("load", "await", "get", "dial", "before ready", "ready")
    }
}

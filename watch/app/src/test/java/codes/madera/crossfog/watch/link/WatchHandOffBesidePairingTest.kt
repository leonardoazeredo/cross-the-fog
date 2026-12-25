package codes.madera.crossfog.watch.link

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** A real pairing and a real hand-off over the same stored pin, joined as the app is to join them. */
class WatchHandOffBesidePairingTest {
    @get:Rule val tmp: TemporaryFolder = TemporaryFolder()

    private fun check(before: String) {
        TestPhone().use { old -> TestPhone(HandOffKeys.other).use { next -> check(before, old, next) } }
    }

    private fun check(
        before: String,
        old: TestPhone,
        next: TestPhone,
    ) {
        val dir = tmp.newFolder()
        HandOffRig(dir).use { hands ->
            PairingRig(dir).use { pairing -> pairAnother(before, old, next, hands, pairing) }
        }
    }

    private fun pairAnother(
        before: String,
        old: TestPhone,
        next: TestPhone,
        hands: HandOffRig,
        pairing: PairingRig,
    ) {
        hands.address = old.address
        hands.walk(ID_A)
        val gate = if (before in STEPS) hands.holdAt(before) else null
        if (before == AWAY) hands.handOff.left()
        if (before != NOTHING) hands.handOff.walkSaved()
        gate?.awaitArrival(before)
        pairing.at["replaced"] = hands.handOff::forgetPhone
        pairing.phone(pairing.openToCode().scanned(), HandOffKeys.other).assertPairs()
        pairing.awaitState(PairingState.Paired)
        pairing.awaitIdle()

        val dials = hands.dialled.size
        // An attempt that is held can take one along as it ends.
        hands.found += List(2) { next.address }
        hands.handOff.paired()
        gate?.open()
        if (before == AWAY) {
            hands.awaitIdle()
            assertEquals("none with the app away", 0, hands.count("+net"))
            assertTrue("the old address is still there", hands.address == null)
            hands.handOff.appOpened()
        }
        eventually("the walk at the new phone") { ID_A in next.stored }
        next.hangUp()
        hands.awaitIdle()
        assertEquals("walks at the old phone", 0, old.stored.size)
        assertTrue("one dial, of the new phone", hands.dialled.drop(dials) == listOf(next.address))
        assertTrue("the new phone's address is stored", hands.address == next.address)
    }

    /** Wherever the attempt for the old phone is when another one has been paired, in a ready session too. */
    @Test
    fun onceAnotherPhoneIsPairedTheOldOneIsNotDialledAndGetsNoWalk() =
        (listOf(NOTHING, AWAY) + STEPS).forEach { before ->
            try {
                check(before)
            } catch (e: Throwable) {
                throw AssertionError("$before: ${e.message}", e)
            }
        }

    private companion object {
        const val NOTHING = "no attempt"
        const val AWAY = "one that is owed"
        val STEPS = listOf("load", "await", "get", "dial", "before ready", "ready")
    }
}

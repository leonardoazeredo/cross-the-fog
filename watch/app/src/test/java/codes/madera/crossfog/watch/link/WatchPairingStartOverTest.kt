package codes.madera.crossfog.watch.link

import codes.madera.crossfog.link.LinkConfig
import codes.madera.crossfog.link.spkiHash
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeFalse
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.security.Key
import java.security.KeyStoreException
import java.security.UnrecoverableKeyException
import java.util.concurrent.CountDownLatch
import kotlin.concurrent.thread

/** A stored pairing whose key does not load: when giving it up is offered, and what that does. */
class WatchPairingStartOverTest {
    @get:Rule val tmp: TemporaryFolder = TemporaryFolder()

    private lateinit var dir: File
    private lateinit var rig: PairingRig
    private val names = listOf("get", "clear", "key?", "load", "make", "remove", "replaced", "replace", "wifi")
    private val first = PairingState.KeyUnusable(again = false)
    private val second = PairingState.KeyUnusable(again = true)

    private fun newRig() {
        dir = tmp.newFolder()
        rig = PairingRig(dir)
        rig.stored.put(HandOffKeys.phone.spkiHash())
        breakTheKey()
    }

    /** As it is from Android 12 on: whoever asks for it at all gets the throw. */
    private fun breakTheKey() {
        rig.at["key?"] = { throw UnrecoverableKeyException("broken") }
        rig.at["load"] = { error("the link identity has no certificate") }
    }

    private fun mendTheKey() = listOf("key?", "load").forEach(rig.at::remove)

    @Before
    fun before() = newRig()

    @After
    fun after() = rig.close()

    private fun forEach(
        cases: List<String>,
        test: (String) -> Unit,
    ) = cases.forEach {
        rig.close()
        newRig()
        try {
            test(it)
        } catch (e: Throwable) {
            throw AssertionError("$it: ${e.message}", e)
        }
    }

    /** One more attempt, to its end. */
    private fun awaitEndOf(begin: () -> Unit): PairingState {
        begin()
        rig.awaitIdle()
        return rig.state
    }

    private fun failTwice() {
        assertEquals(first, awaitEndOf(rig.pairing::open))
        assertEquals(second, awaitEndOf(rig.pairing::again))
        rig.steps.clear()
    }

    private fun assertUntouched() {
        assertEquals(0, rig.count("remove") + rig.count("replaced") + rig.count("make") + rig.count("replace"))
        rig.assertStored(HandOffKeys.phone)
    }

    // When it is offered.

    @Test
    fun twiceInARowIsTheOfferAndSoIsEveryTimeAfterIt() {
        failTwice()
        assertEquals(second, awaitEndOf(rig.pairing::again))
        assertUntouched()
        assertEquals("pairing ended: KeyUnusable(again=true)", rig.logged.last())
    }

    @Test
    fun anotherEndInBetweenBeginsTheCountAgain() =
        forEach(listOf("wifi", "get", "clear")) { step ->
            assertEquals(first, awaitEndOf(rig.pairing::open))
            rig.at[step] = ::busy
            if (step == "wifi") mendTheKey()
            assertEquals(PairingState.Failed, awaitEndOf(rig.pairing::again))
            rig.at.remove(step)
            breakTheKey()
            assertEquals(first, awaitEndOf(rig.pairing::again))
            assertEquals(second, awaitEndOf(rig.pairing::again))
        }

    @Test
    fun leavingInBetweenBeginsTheCountAgain() {
        assertEquals(first, awaitEndOf(rig.pairing::open))
        rig.pairing.leave()
        failTwice()
        rig.pairing.leave()
        assertEquals(first, awaitEndOf(rig.pairing::open))
    }

    /** Not a pin that cannot be read or cleared, not a link that does not build, not Wi-Fi. */
    @Test
    fun noOtherFailureLeadsThere() =
        forEach(listOf("pins", "get", "clear", "wifi", "listen", "no Wi-Fi")) { step ->
            mendTheKey()
            rig.at[step] = ::busy
            rig.hasWifi = step != "no Wi-Fi"
            val end = if (rig.hasWifi) PairingState.Failed else PairingState.NoWifi
            assertEquals(end, awaitEndOf(rig.pairing::open))
            repeat(2) { assertEquals(end, awaitEndOf(rig.pairing::again)) }
            assertUntouched()
        }

    /** The look for the key, and the load where the look says that it is there, as on Android 10 and 11. */
    @Test
    fun eachWayAKeyCanFailLeadsThereAndTheyCountTogether() =
        forEach(listOf("key? key?", "load load", "key? load", "load key?")) { steps ->
            val (one, other) = steps.split(' ')
            mendTheKey()
            rig.at[one] = ::busy
            assertEquals(first, awaitEndOf(rig.pairing::open))
            mendTheKey()
            rig.at[other] = ::busy
            assertEquals(second, awaitEndOf(rig.pairing::again))
            assertUntouched()
        }

    /** It is about the process and not about the key. */
    @Test
    fun anErrorInThoseTwoDoesNot() =
        forEach(listOf("key?", "load")) { step ->
            mendTheKey()
            rig.at[step] = { throw OutOfMemoryError() }
            assertEquals(PairingState.Failed, awaitEndOf(rig.pairing::open))
            repeat(2) { assertEquals(PairingState.Failed, awaitEndOf(rig.pairing::again)) }
            assertUntouched()
        }

    /** The key could not be made, which a pairing with no pin has no way out of. */
    @Test
    fun withNoPinItIsNotOffered() {
        rig.stored.clear()
        rig.at["replace"] = { throw KeyStoreException("busy") }
        assertEquals(PairingState.Failed, awaitEndOf(rig.pairing::open))
        assertEquals(PairingState.Failed, awaitEndOf(rig.pairing::again))
        assertEquals(0, rig.count("remove"))
    }

    @Test
    fun itCannotBeAskedForFromAnyOtherState() {
        rig.pairing.startOver()
        assertEquals(PairingState.Idle, rig.state)
        assertEquals(first, awaitEndOf(rig.pairing::open))
        rig.pairing.startOver()
        assertEquals(first, rig.state)
        rig.at["get"] = ::busy
        assertEquals(PairingState.Failed, awaitEndOf(rig.pairing::again))
        rig.pairing.startOver()
        assertEquals(PairingState.Failed, rig.state)
        rig.pairing.leave()
        rig.at.clear()
        rig.openToCode()
        rig.pairing.startOver()
        assertTrue("the code is gone", rig.state is PairingState.Showing)
        assertUntouched()
    }

    // What it does.

    @Test
    fun itRemovesThePinForgetsThePhoneMakesAKeyAndShowsACode() {
        failTwice()
        rig.at["replaced"] = {
            // The new phone is news too, later.
            rig.at.remove("replaced")
            rig.assertStored(null)
        }
        rig.at["replace"] = { rig.assertStored(null) }
        rig.pairing.startOver()
        val code = rig.awaitCode()
        assertEquals(listOf("remove", "replaced", "get", "key?", "replace", "wifi"), rig.steps.filter { it in names })
        rig.phone(code.scanned(), HandOffKeys.other).assertPairs()
        rig.awaitState(PairingState.Paired)
        rig.assertStored(HandOffKeys.other)
    }

    @Test
    fun aRealKeyThatIsBrokenIsReplaced() = assertReplaced { throw UnrecoverableKeyException("broken") }

    /** Nothing but its use says so, and starting over must not end with the same key. */
    @Test
    fun aRealKeyThatLoadsAndCannotSignIsReplaced() = assertReplaced { DeadKey() }

    /** The real identity over a Keystore that fails as Android's does. Only the making of a key is left out. */
    private fun assertReplaced(broken: () -> Key) {
        var key = broken
        rig.close()
        withKeystore({ key() }, HandOffKeys.watch.chain.toTypedArray()) {
            val keys =
                LinkIdentity(
                    isPresent = { WatchKeystoreIdentity.exists() },
                    load = { WatchKeystoreIdentity.load() },
                    make = { WatchKeystoreIdentity.loadOrCreate() },
                    replace = {
                        key = { HandOffKeys.watch.key }
                        WatchKeystoreIdentity.load()
                    },
                )
            rig = PairingRig(dir, keys = keys)
            failTwice()
            rig.assertStored(HandOffKeys.phone)
            rig.pairing.startOver()
            rig.phone(rig.awaitCode().scanned(), HandOffKeys.other).assertPairs()
            rig.awaitState(PairingState.Paired)
            rig.assertStored(HandOffKeys.other)
            assertEquals(1, rig.count("replace"))
        }
    }

    /** A Keystore that only failed for a while: the key is as good as before. */
    @Test
    fun aKeyThatLoadsAgainIsKept() {
        failTwice()
        mendTheKey()
        rig.pairing.startOver()
        rig.phone(rig.awaitCode().scanned()).assertPairs()
        assertEquals(0, rig.count("replace") + rig.count("make"))
        rig.assertStored(HandOffKeys.phone)
    }

    @Test
    fun askingTwiceIsOneAttempt() {
        failTwice()
        val gate = rig.holdAt("pins")
        rig.pairing.startOver()
        rig.pairing.startOver()
        assertEquals(PairingState.Starting, rig.state)
        gate.awaitArrival("the attempt")
        rig.pairing.startOver()
        gate.open()
        rig.awaitCode()
        assertEquals(listOf(1, 1, 1), listOf("pins", "remove", "replaced").map(rig::count))
    }

    /** The next attempt after it is one like any other. */
    @Test
    fun anotherCodeAfterItRemovesNothing() {
        failTwice()
        rig.hasWifi = false
        assertEquals(PairingState.NoWifi, awaitEndOf(rig.pairing::startOver))
        rig.stored.put(HandOffKeys.other.spkiHash())
        rig.at.clear()
        assertEquals(PairingState.NoWifi, awaitEndOf(rig.pairing::again))
        assertEquals(1, rig.count("remove"))
        rig.assertStored(HandOffKeys.other)
    }

    @Test
    fun aRemovalThatThrowsLeavesThePairingAndIsLoggedByItsClass() {
        failTwice()
        rig.logged.clear()
        rig.at["remove"] = ::busy
        assertEquals(PairingState.Failed, awaitEndOf(rig.pairing::startOver))
        assertUntouchedBut("remove")
        assertEquals(listOf("pairing: IOException", "pairing ended: Failed"), rig.logged.toList())
        rig.at.remove("remove")
        assertEquals("the count begins again", first, awaitEndOf(rig.pairing::again))
    }

    /** The same by the real store. */
    @Test
    fun aPinThatCannotBeDeletedStaysAndNoKeyIsMade() {
        assumeFalse("root writes to any folder", System.getProperty("user.name") == "root")
        failTwice()
        check(rig.linkDir.setWritable(false))
        try {
            assertEquals(PairingState.Failed, awaitEndOf(rig.pairing::startOver))
        } finally {
            rig.linkDir.setWritable(true)
        }
        assertUntouchedBut("remove")
    }

    private fun assertUntouchedBut(step: String) {
        assertEquals(listOf(step), rig.steps.filter { it in names })
        rig.assertStored(HandOffKeys.phone)
    }

    @Test
    fun aHandOffThatThrowsIsLoggedAndTheCodeIsShown() {
        failTwice()
        rig.at["replaced"] = { error("no hand-off") }
        rig.pairing.startOver()
        rig.awaitCode()
        assertTrue("pairing: IllegalStateException" in rig.logged)
    }

    // Leaving it.

    @Test
    fun leavingBeforeTheRemovalChangesNothing() {
        failTwice()
        val gate = rig.holdAt("pins")
        rig.pairing.startOver()
        gate.awaitArrival("the attempt")
        rig.leaveAtOnce()
        gate.open()
        rig.awaitIdle()
        assertUntouched()
        assertEquals(first, awaitEndOf(rig.pairing::open))
    }

    /** Nobody who leaves waits for the disk, and an address does not outlive its pin. */
    @Test
    fun leavingWhileThePinIsRemovedReturnsAtOnceAndForgetsThePhoneAndMakesNoKey() =
        forEach(listOf("remove", "removed")) { step ->
            failTwice()
            val gate = rig.holdAt(step)
            rig.pairing.startOver()
            gate.awaitArrival(step)
            rig.leaveAtOnce()
            gate.open()
            rig.awaitIdle()
            assertEquals(PairingState.Idle, rig.state)
            assertEquals(listOf("remove", "replaced"), rig.steps.filter { it in names })
            rig.assertStored(null)
        }

    @Test
    fun startingOverWaitsForNothing() {
        failTwice()
        val gate = rig.holdAt("remove")
        val returned = CountDownLatch(1)
        thread {
            rig.pairing.startOver()
            returned.countDown()
        }
        returned.within("the return")
        gate.awaitArrival("the removal")
        assertEquals(PairingState.Starting, rig.state)
    }

    /** As when the process is killed there: another one finds no pin beside the broken key. */
    @Test
    fun endedBetweenTheRemovalAndTheNewKeyTheNextPairingWorks() {
        failTwice()
        rig.at["replaced"] = { rig.pairing.leave() }
        rig.pairing.startOver()
        rig.awaitIdle()
        rig.close()
        rig = PairingRig(dir)
        breakTheKey()
        rig.assertStored(null)
        rig.phone(rig.openToCode().scanned(), HandOffKeys.other).assertPairs()
        assertEquals(1, rig.count("replace"))
        rig.awaitState(PairingState.Paired)
        rig.assertStored(HandOffKeys.other)
    }

    // The walks.

    /** The real queue and a real hand-off: what waited for the old phone goes to the next one as it was. */
    @Test
    fun walksThatWaitedForTheOldPhoneGoToTheNextOne() {
        val next = TestPhone(HandOffKeys.other)
        val hands = HandOffRig(dir, RealClock, LinkConfig(silenceTimeoutMs = 300))
        try {
            listOf(ID_A, ID_B, ID_C).forEach(hands::walk)
            hands.link.outbox.setAside(ID_B)
            hands.address = next.address
            val walks = File(dir, "outbox")

            fun files() = walks.walk().filter { it.isFile }.associate { it.relativeTo(walks).path to it.readText() }
            val before = files()
            assertEquals(3, before.size)

            failTwice()
            rig.at["replaced"] = hands.handOff::forgetPhone
            rig.pairing.startOver()
            val code = rig.awaitCode()
            hands.awaitIdle()
            assertEquals("the old phone's address", null, hands.address)
            assertTrue("a walk was changed", before == files())
            rig.phone(code.scanned(), HandOffKeys.other).assertPairs()
            rig.awaitState(PairingState.Paired)
            rig.awaitIdle()
            hands.awaitIdle()
            assertTrue("a walk was changed", before == files())

            hands.address = next.address
            hands.handOff.walkSaved()
            hands.awaitIdle()
            assertEquals(listOf(ID_A, ID_C), next.stored.sorted())
            assertEquals(1, hands.link.outbox.asideCount())
        } finally {
            hands.close()
            next.close()
        }
    }

    // The way out that keeps a result.

    @Test
    fun aResultStaysForWhoComesBackAndARunningAttemptDoesNot() {
        rig.at.clear()
        rig.pairing.leaveUnlessEnded()
        assertEquals(PairingState.Idle, rig.state)
        val gate = rig.holdAt("pins")
        rig.pairing.open()
        gate.awaitArrival("the attempt")
        rig.pairing.leaveUnlessEnded()
        assertEquals("while it starts", PairingState.Idle, rig.state)
        gate.open()

        val code = rig.openToCode()
        rig.pairing.leaveUnlessEnded()
        assertEquals("with a code shown", PairingState.Idle, rig.state)
        rig.awaitIdle()
        assertTrue("another code", rig.openToCode() !== code)

        val (phone, _) = rig.phoneHeldAt(1, rig.awaitCode().scanned())
        rig.awaitState(PairingState.Pairing)
        rig.pairing.leaveUnlessEnded()
        assertEquals("in a connection", PairingState.Idle, rig.state)
        phone.cut()

        rig.phone(rig.openToCode().scanned()).assertPairs()
        rig.awaitState(PairingState.Paired)
        rig.pairing.leaveUnlessEnded()
        assertEquals(PairingState.Paired, rig.state)
        rig.pairing.leave()
        assertEquals(PairingState.Idle, rig.state)
    }
}

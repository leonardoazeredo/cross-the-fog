package codes.madera.crossfog.watch.link

import codes.madera.crossfog.link.Identity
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
import java.security.KeyStoreException

/** When a pairing loads this watch's key, makes one, replaces one or stops, and what becomes of an old pin. */
class WatchPairingKeyTest {
    @get:Rule val tmp: TemporaryFolder = TemporaryFolder()

    private lateinit var rig: PairingRig
    private val names = listOf("get", "clear", "key?", "load", "make", "replace", "wifi")
    private val keySteps get() = rig.steps.filter { it in names }

    @Before
    fun before() {
        rig = PairingRig(tmp.newFolder())
    }

    @After
    fun after() = rig.close()

    private fun withOldPin() = rig.stored.put(HandOffKeys.other.spkiHash())

    private fun notLoading(): Unit = error("the link identity has no certificate")

    /** Before anything that costs battery. */
    private fun assertFails(
        vararg steps: String,
        state: PairingState = PairingState.Failed,
    ) {
        rig.pairing.open()
        rig.awaitState(state)
        rig.awaitIdle()
        assertEquals(steps.toList(), keySteps)
    }

    private fun assertPairs(vararg steps: String) {
        val code = rig.openToCode()
        assertEquals(steps.toList() + "wifi", keySteps)
        rig.phone(code.scanned()).assertPairs()
        rig.awaitState(PairingState.Paired)
        rig.assertStored(HandOffKeys.phone)
    }

    @Test
    fun aKeyThatIsThereIsOnlyLoaded() = assertPairs("get", "key?", "load")

    @Test
    fun aKeyThatIsAbsentIsMade() {
        rig.hasKey = false
        assertPairs("get", "key?", "make")
    }

    @Test
    fun besideAPinAKeyThatIsThereIsOnlyLoadedAndThePinStaysUntilTheNewOne() {
        withOldPin()
        rig.at["store"] = { rig.assertStored(HandOffKeys.other) }
        assertPairs("get", "clear", "key?", "load")
    }

    /** The new key would make the old pin read as a pairing. */
    @Test
    fun anOldPinWhoseKeyIsAbsentIsClearedBeforeAKeyIsMade() {
        withOldPin()
        rig.hasKey = false
        rig.at["make"] = { rig.assertStored(null) }
        assertPairs("get", "clear", "key?", "make")
        assertEquals("pairing cleared: its key is gone", rig.logged.first())
    }

    @Test
    fun besideAPinALookForTheKeyThatThrowsChangesNothing() {
        withOldPin()
        rig.at["key?"] = { throw KeyStoreException("busy") }
        assertFails("get", "clear", "key?", state = PairingState.KeyUnusable(again = false))
        rig.assertStored(HandOffKeys.other)
        assertEquals("pairing key not usable: KeyStoreException", rig.logged.first())
    }

    @Test
    fun besideAPinAKeyThatDoesNotLoadIsNotReplaced() {
        withOldPin()
        rig.at["load"] = ::notLoading
        assertFails("get", "clear", "key?", "load", state = PairingState.KeyUnusable(again = false))
        rig.assertStored(HandOffKeys.other)
        assertEquals("pairing key not usable: IllegalStateException", rig.logged.first())
    }

    @Test
    fun withNoPinAKeyThatDoesNotLoadIsReplaced() {
        rig.at["load"] = ::notLoading
        assertPairs("get", "key?", "load", "replace")
        assertEquals("pairing key not usable: IllegalStateException", rig.logged.first())
    }

    @Test
    fun withNoPinAKeyThatCannotSignIsReplaced() {
        rig.close()
        val dead =
            object : Identity by HandOffKeys.watch {
                override val key = DeadKey()
            }
        rig = PairingRig(tmp.newFolder(), keys = LinkIdentity({ true }, { dead }, { dead }, { HandOffKeys.watch }))
        assertPairs("get", "key?", "load", "replace")
        assertEquals("pairing key not usable: InvalidKeyException", rig.logged.first())
    }

    @Test
    fun withNoPinALookForTheKeyThatThrowsReplacesIt() {
        rig.at["key?"] = { throw KeyStoreException("busy") }
        assertPairs("get", "key?", "replace")
    }

    @Test
    fun aKeystoreThatIsDownForEverythingFailsAndTheNextAttemptRuns() {
        rig.at["key?"] = { throw KeyStoreException("busy") }
        rig.at["replace"] = { throw KeyStoreException("busy") }
        assertFails("get", "key?", "replace")
        rig.assertStored(null)
        rig.assertPairsAgain()
    }

    @Test
    fun anErrorOnTheWayToTheKeyMakesNoNewOne() {
        rig.at["load"] = { throw OutOfMemoryError() }
        assertFails("get", "key?", "load")
        rig.at["key?"] = { throw OutOfMemoryError() }
        rig.pairing.again()
        rig.awaitIdle()
        assertEquals(PairingState.Failed, rig.state)
        assertEquals(0, rig.count("replace") + rig.count("make"))
    }

    @Test
    fun aPinThatCannotBeReadMakesNoKey() {
        val pin = File(rig.linkDir, WatchLinkNames.PIN_FILE)
        pin.mkdirs()
        rig.hasKey = false
        assertFails("get")
        pin.delete()
        rig.assertPairsAgain()
    }

    @Test
    fun aPinThatCannotBeClearedMakesNoKey() {
        assumeFalse("root writes to any folder", System.getProperty("user.name") == "root")
        withOldPin()
        rig.hasKey = false
        check(rig.linkDir.setWritable(false))
        try {
            assertFails("get", "clear", "key?")
        } finally {
            rig.linkDir.setWritable(true)
        }
        rig.assertStored(HandOffKeys.other)
    }

    /** Whatever ends an attempt before the phone's confirmation. */
    @Test
    fun anOldPinSurvivesEveryEndBeforeTheConfirmation() {
        withOldPin()
        val code = rig.openToCode()
        rig.phoneHeldAt(1, code.scanned()).first.cut()
        rig.awaitCode(PairingNotice.CONNECTION_LOST)
        repeat(3) { rig.phone(code.scanned().withCode()).awaitEnd() }
        rig.awaitState(PairingState.TooManyTries)
        rig.assertStored(HandOffKeys.other)

        rig.pairing.again()
        rig.awaitCode()
        rig.requests.last().onLost()
        rig.awaitState(PairingState.NoWifi)
        rig.assertStored(HandOffKeys.other)

        rig.pairing.again()
        rig.phoneHeldAt(3, rig.awaitCode().scanned()).first.cut()
        rig.awaitState(PairingState.Failed)
        rig.assertStored(HandOffKeys.other)

        rig.pairing.again()
        rig.awaitCode()
        rig.moveClock(5 * 60_000)
        rig.awaitState(PairingState.Expired)
        rig.assertStored(HandOffKeys.other)
        assertTrue("another phone was reported", rig.count("replaced") == 0)
    }
}

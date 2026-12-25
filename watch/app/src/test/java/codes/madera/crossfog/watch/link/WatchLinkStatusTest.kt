package codes.madera.crossfog.watch.link

import codes.madera.crossfog.link.ItemKind
import codes.madera.crossfog.link.ItemLedger
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeFalse
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.security.KeyStoreException
import java.security.UnrecoverableKeyException
import kotlin.concurrent.thread

class WatchLinkStatusTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val pins by lazy { FilePinStore(File(tmp.root, "link"), {}) }
    private val ledger = ItemLedger(MemoryLedger(), ItemKind.ACTIVITY)
    private val box get() = WatchOutbox(File(tmp.root, "outbox"), ledger, {})

    private fun link(identityPresent: () -> Boolean = { true }) =
        WatchLink(
            outbox = box,
            ledger = ledger,
            routes = WatchRoutes(MemoryIndex(), { _, _ -> "" }, { false }, { true }, {}, {}),
            pins = pins,
            identityPresent = identityPresent,
        )

    @Test
    fun aFreshWatchIsNotPairedAndHasNoWalksWaiting() {
        val status = link().status()
        assertFalse(status.paired)
        assertEquals(0, status.asideWalks)
    }

    @Test
    fun aPinTogetherWithItsKeyIsPaired() {
        pins.put(ByteArray(32) { 1 })
        assertTrue(link().status().paired)
    }

    @Test
    fun aPinWhoseKeyIsGoneIsNotPairedAndIsCleared() {
        pins.put(ByteArray(32) { 1 })
        assertFalse(link { false }.status().paired)
        assertNull(pins.get())
    }

    @Test
    fun anIdentityCheckThatThrowsReadsAsNotPairedButKeepsThePin() {
        pins.put(ByteArray(32) { 1 })
        assertFalse(link { throw IllegalStateException("keystore") }.status().paired)
        assertTrue(pins.get() != null)
    }

    @Test
    fun aPinThatCannotBeReadReadsAsNotPairedAndStaysWhateverTheKeystoreSays() {
        val file = File(tmp.root, "link/${WatchLinkNames.PIN_FILE}")
        file.mkdirs()
        assertFalse(link().status().paired)
        assertFalse(link { false }.status().paired)
        assertTrue("it was cleared", file.isDirectory)
    }

    // The look of the hand-off.

    @Test
    fun theOtherLookThrowsForAPinWithNoKeyAndLeavesIt() {
        assertFalse("no pin", link { false }.isPaired())
        pins.put(pin)
        assertTrue(link { true }.isPaired())
        assertThrows(UnrecoverableKeyException::class.java) { link { false }.isPaired() }
        assertThrows(KeyStoreException::class.java) { link { throw KeyStoreException("busy") }.isPaired() }
        assertArrayEquals(pin, pins.get())
    }

    @Test
    fun walksSetAsideAreCounted() {
        val l = link()
        l.outbox.add("<gpx>a</gpx>".toByteArray(), "v")
        val id = l.outbox.next()!!.activityId
        l.outbox.setAside(id)
        assertEquals(1, l.status().asideWalks)
    }

    private val pin = ByteArray(32) { 1 }

    /** A paired link whose status hears [first] when it asks for the key, and [second] when it asks again. */
    private fun pairedLink(
        first: (WatchLink) -> Boolean,
        second: (WatchLink) -> Boolean,
    ): WatchLink {
        lateinit var l: WatchLink
        var asked = 0
        l = link { if (asked++ == 0) first(l) else second(l) }
        l.pins.put(pin)
        return l
    }

    @Test
    fun theSamePinStoredAgainAfterTheKeyReadAsGoneStays() {
        val l =
            pairedLink(
                first = {
                    it.pins.put(pin)
                    false
                },
                second = { true },
            )
        assertTrue(l.status().paired)
        assertArrayEquals(pin, l.pins.get())
    }

    @Test
    fun aKeystoreThatFailsOnTheSecondQuestionKeepsThePinAndReadsAsNotPaired() {
        val l = pairedLink(first = { false }, second = { throw KeyStoreException("busy") })
        assertFalse(l.status().paired)
        assertArrayEquals(pin, l.pins.get())
    }

    @Test
    fun aPinStoredWhileAStaleOneIsBeingClearedStays() {
        val later = ByteArray(32) { 2 }
        var pairing: Thread? = null
        val l =
            pairedLink(
                first = { false },
                second = { link ->
                    // Limited, because the store lets the new pin in only once the old one is cleared.
                    pairing = thread { link.pins.put(later) }.apply { join(1000) }
                    false
                },
            )
        assertFalse(l.status().paired)
        pairing!!.join()
        assertArrayEquals(later, l.pins.get())
    }

    @Test
    fun aPinRemovedWhileTheStatusAsksForTheKeyReadsAsNotPaired() {
        val l =
            pairedLink(
                first = {
                    it.pins.clear()
                    false
                },
                second = { true },
            )
        assertFalse(l.status().paired)
    }

    @Test
    fun aStalePinThatCannotBeClearedStaysAndReadsAsNotPaired() {
        assumeFalse("root writes to any folder", System.getProperty("user.name") == "root")
        val l = link { false }
        l.pins.put(pin)
        val linkDir = File(tmp.root, "link")
        check(linkDir.setWritable(false))
        try {
            assertFalse(l.status().paired)
            assertArrayEquals(pin, l.pins.get())
        } finally {
            linkDir.setWritable(true)
        }
    }
}

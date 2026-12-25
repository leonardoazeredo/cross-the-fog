package codes.madera.crossfog.watch.link

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeFalse
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress

class WatchLinkFilesTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val dir get() = File(tmp.root, "link")
    private val pin = ByteArray(32) { it.toByte() }

    @Test
    fun aPinRoundTripsAndSurvivesANewInstance() {
        FilePinStore(dir, {}).put(pin)
        assertArrayEquals(pin, FilePinStore(dir, {}).get())
    }

    @Test
    fun noFileIsNoPin() {
        assertNull(FilePinStore(dir, {}).get())
    }

    @Test
    fun aPinThatCannotBeReadIsNotNoPin() {
        // A folder in its place is there and gives no bytes, whoever runs the test.
        File(dir, WatchLinkNames.PIN_FILE).mkdirs()
        assertThrows(IOException::class.java) { FilePinStore(dir, {}).get() }
    }

    @Test
    fun aPinOfTheWrongSizeReadsAsNoPin() {
        dir.mkdirs()
        File(dir, WatchLinkNames.PIN_FILE).writeBytes(ByteArray(31))
        assertNull(FilePinStore(dir, {}).get())
    }

    @Test
    fun aPinOfTheWrongSizeIsRefusedOnWrite() {
        assertThrows(IllegalArgumentException::class.java) { FilePinStore(dir, {}).put(ByteArray(5)) }
    }

    @Test
    fun clearRemovesThePinAndClearingTwiceIsFine() {
        val store = FilePinStore(dir, {})
        store.put(pin)
        store.clear()
        store.clear()
        assertNull(store.get())
    }

    @Test
    fun clearingWhenNothingWasEverWrittenNeedsNoDirectory() {
        val strict = { d: File -> if (!d.isDirectory) throw IOException("no such directory") }
        FilePinStore(dir, strict).clear()
    }

    @Test
    fun aPutThatFailsBeforeTheRenameLeavesTheOldPinExactly() {
        val store = FilePinStore(dir, {})
        store.put(pin)
        File(dir, "${WatchLinkNames.PIN_FILE}.tmp").mkdir()
        assertThrows(IOException::class.java) { store.put(ByteArray(32) { 9 }) }
        assertArrayEquals(pin, FilePinStore(dir, {}).get())
    }

    @Test
    fun theLinkDirectoryIsSyncedAfterEveryWriteNotOnlyTheFirst() {
        val synced = mutableListOf<File>()
        val store = FilePinStore(dir, { synced += it })
        store.put(pin)
        synced.clear()
        store.put(ByteArray(32) { 9 })
        assertEquals(listOf(dir), synced)
    }

    @Test
    fun theLedgerTextRoundTrips() {
        val store = FileLedgerStore(dir, {})
        assertNull(store.read())
        store.write("ledger1 4\n")
        assertEquals("ledger1 4\n", FileLedgerStore(dir, {}).read())
    }

    @Test
    fun persistedNamesArePinned() {
        assertEquals("outbox", WatchLinkNames.OUTBOX_DIR)
        assertEquals("aside", WatchLinkNames.ASIDE_DIR)
        assertEquals("link", WatchLinkNames.LINK_DIR)
        assertEquals("pin.v1", WatchLinkNames.PIN_FILE)
        assertEquals("address.v1", WatchLinkNames.ADDRESS_FILE)
        assertEquals("ledger.v1", WatchLinkNames.LEDGER_FILE)
        assertEquals("unqueued.v1", WatchLinkNames.UNQUEUED_FILE)
        assertEquals("crossfog.link.watch.v1", WatchLinkNames.IDENTITY_ALIAS)
        assertEquals("link_routes", WatchLinkNames.ROUTES_PREFS)
        assertEquals("route-", WatchLinkNames.ROUTE_FILE_PREFIX)
    }

    /** Runs [block] while nothing in [folder] can be looked up. */
    private fun whileNotSearchable(
        folder: File,
        block: () -> Unit,
    ) {
        assumeFalse("root searches any folder", System.getProperty("user.name") == "root")
        check(folder.setExecutable(false))
        try {
            block()
        } finally {
            folder.setExecutable(true)
        }
    }

    @Test
    fun aPinThatCannotBeLookedUpIsNotNoPin() {
        val store = FilePinStore(dir, {})
        store.put(pin)
        whileNotSearchable(dir) { assertThrows(IOException::class.java) { store.get() } }
    }

    @Test
    fun clearingAPinThatCannotBeLookedUpThrows() {
        val store = FilePinStore(dir, {})
        store.put(pin)
        whileNotSearchable(dir) { assertThrows(IOException::class.java) { store.clear() } }
        assertArrayEquals(pin, store.get())
    }

    @Test
    fun clearingAPinWhoseFolderCannotBeLookedUpThrows() {
        val parent = File(tmp.root, "parent")
        val store = FilePinStore(File(parent, "link"), {})
        store.put(pin)
        whileNotSearchable(parent) { assertThrows(IOException::class.java) { store.clear() } }
        assertArrayEquals(pin, store.get())
    }

    // The phone's last address. Made up, from the blocks that are kept for examples.

    private val ip = byteArrayOf(192.toByte(), 0, 2, 200.toByte())
    private val address = InetSocketAddress(InetAddress.getByAddress(ip), 61471)
    private val addressFile get() = File(dir, WatchLinkNames.ADDRESS_FILE)

    private fun addresses(syncDir: (File) -> Unit = {}) = FileAddressStore({ dir }, syncDir)

    @Test
    fun anAddressRoundTripsAndSurvivesANewInstance() {
        addresses().put(address)
        assertTrue("the same address and port", addresses().get() == address)
        assertArrayEquals(byteArrayOf(192.toByte(), 0, 2, 200.toByte(), 0xF0.toByte(), 0x1F), addressFile.readBytes())
    }

    @Test
    fun aNewAddressTakesThePlaceOfTheOldOne() {
        addresses().put(InetSocketAddress(address.address, 1))
        addresses().put(address)
        assertTrue("the new one", addresses().get() == address)
    }

    @Test
    fun anAddressFileThatIsMissingOrNotOneAddressReadsAsNone() {
        assertNull("no folder", addresses().get())
        dir.mkdirs()
        assertNull("no file", addresses().get())
        for (size in listOf(0, 4, 5, 7)) {
            addressFile.writeBytes(ByteArray(size) { 1 })
            assertNull("$size bytes", addresses().get())
        }
    }

    @Test
    fun anAddressThatCannotBeReadIsNoneAndAPutThatCannotReplaceItThrows() {
        // A folder in its place is there and gives no bytes, whoever runs the test.
        File(addressFile, "in it").mkdirs()
        assertNull(addresses().get())
        assertThrows(IOException::class.java) { addresses().put(address) }
        assertThrows(IOException::class.java) { addresses().clear() }
    }

    @Test
    fun onlyAnIpv4AddressIsStored() {
        val ipv6 = InetSocketAddress(InetAddress.getByAddress(ByteArray(16) { 1 }), 1)
        for (other in listOf(ipv6, InetSocketAddress.createUnresolved("phone", 1))) {
            assertThrows(IllegalArgumentException::class.java) { addresses().put(other) }
        }
        assertNull(addresses().get())
    }

    @Test
    fun aClearedAddressIsGoneForGoodAndAClearOfNothingIsFine() {
        addresses { throw IOException("no such directory") }.clear()
        addresses().put(address)
        val synced = mutableListOf<File>()
        addresses { synced += it }.clear()
        assertNull(addresses().get())
        assertEquals("else a crash could bring it back", listOf(dir), synced)
        addresses().clear()
    }

    @Test
    fun theFolderOfTheAddressIsAskedForAtEachUseOnly() {
        var asked = 0
        val store = FileAddressStore({ dir.also { asked++ } }, {})
        assertEquals(0, asked)
        store.get()
        assertEquals(1, asked)
    }
}

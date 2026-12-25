package codes.madera.crossfog.watch.link

import codes.madera.crossfog.link.ItemKind
import codes.madera.crossfog.link.ItemLedger
import codes.madera.crossfog.link.Messages
import codes.madera.crossfog.link.Ping
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.nio.file.Files

class WatchOutboxTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val ledgerStore = MemoryLedger()
    private val dir get() = File(tmp.root, "outbox")

    private fun ledger() = ItemLedger(ledgerStore, ItemKind.ACTIVITY)

    private fun outbox(
        syncDir: (File) -> Unit = {},
        ledger: ItemLedger = ledger(),
        deleteFile: (File) -> Boolean = File::delete,
        log: (String) -> Unit = {},
        readFile: (File) -> ByteArray = File::readBytes,
    ) = WatchOutbox(dir, ledger, syncDir, deleteFile, log, readFile)

    private fun gpx(n: Int = 1) = "<gpx>walk $n</gpx>".toByteArray()

    private fun ids(vararg id: String): () -> String {
        val queue = id.toMutableList()
        return { queue.removeAt(0) }
    }

    @Test
    fun aSavedWalkIsOfferedWithItsGpxAndTheEncodersVersion() {
        val box = outbox()
        val id = box.add(gpx(), "1.4.2", newId = ids(ID_A))
        assertEquals(ID_A, id)
        val offer = box.next()!!
        assertEquals(ID_A, offer.activityId)
        assertEquals("1.4.2", offer.encoderVersion)
        assertEquals("<gpx>walk 1</gpx>", offer.gpx)
        assertNull(offer.routeId)
    }

    @Test
    fun everySaveGetsItsOwnNewId() {
        val box = outbox()
        val first = box.add(gpx(), "v")
        val second = box.add(gpx(), "v")
        assertNotEquals(first, second)
        assertEquals(2, box.queuedCount())
    }

    @Test
    fun itHoldsAWalkThatIsQueuedOrSetAsideAndNoOther() {
        val box = outbox()
        box.add(gpx(), "v", newId = ids(ID_A))
        assertTrue(box.holds(ID_A))
        box.setAside(ID_A)
        assertTrue(box.holds(ID_A))
        assertEquals(false, box.holds(ID_B))
        assertEquals(false, box.holds("../outbox/$ID_A"))
    }

    @Test
    fun theOldestWalkIsOfferedFirst() {
        val box = outbox()
        box.add(gpx(1), "v", newId = ids(ID_A))
        box.add(gpx(2), "v", newId = ids(ID_B))
        File(dir, "$ID_A.json").setLastModified(2_000_000)
        File(dir, "$ID_B.json").setLastModified(1_000_000)
        assertEquals(ID_B, box.next()!!.activityId)
    }

    @Test
    fun deletingRemovesTheWalkAndAbsentIsNotAnError() {
        val box = outbox()
        box.add(gpx(), "v", newId = ids(ID_A))
        box.delete(ID_A)
        box.delete(ID_A)
        assertNull(box.next())
        assertEquals(0, box.queuedCount())
    }

    @Test
    fun aConfirmedWalkWhoseFileStaysIsNotOfferedOrCountedAndItsDeleteIsTriedAgain() {
        var fails = true
        val box = outbox(deleteFile = { !fails && it.delete() })
        box.add(gpx(), "v", newId = ids(ID_A))
        box.delete(ID_A)
        assertNull(box.next())
        assertEquals(0, box.queuedCount())
        assertTrue(box.holds(ID_A))
        fails = false
        assertNull(box.next())
        assertEquals(false, box.holds(ID_A))
    }

    @Test
    fun aFailedDeleteIsLoggedOnceHoweverOftenItIsTriedAgain() {
        val lines = mutableListOf<String>()
        val box = outbox(deleteFile = { false }, log = { lines += it })
        box.add(gpx(), "v", newId = ids(ID_A))
        box.delete(ID_A)
        repeat(3) { box.next() }
        box.delete(ID_A)
        assertEquals(listOf("a confirmed walk could not be deleted"), lines)
    }

    @Test
    fun aDeleteThatThrowsIsAFailedDeleteAndTheLedgerStillHearsTheConfirmation() {
        val l = ledger()
        val box = outbox(ledger = l, deleteFile = { throw SecurityException() })
        box.add(gpx(), "v", newId = ids(ID_A))
        repeat(2) { l.onClosed(storeFailed(ID_A)) }
        box.delete(ID_A)
        assertNull(box.next())
        assertEquals(null, ledgerStore.text?.lines()?.firstOrNull { it.startsWith(ID_A) })
    }

    @Test
    fun aListingThatFailsForgetsNoConfirmedWalk() {
        val box = outbox(deleteFile = { false })
        box.add(gpx(), "v", newId = ids(ID_A))
        box.delete(ID_A)
        try {
            dir.setReadable(false)
            // Root lists it all the same.
            assumeTrue(dir.listFiles() == null)
            assertNull(box.next())
        } finally {
            dir.setReadable(true)
        }
        assertNull(box.next())
    }

    @Test
    fun aConfirmedWalkWhoseFileIsCertainlyGoneIsForgotten() {
        val box = outbox(deleteFile = { false })
        box.add(gpx(1), "v", newId = ids(ID_A))
        box.delete(ID_A)
        File(dir, "$ID_A.json").delete()
        assertNull(box.next())
        // Another instance writes the file, so only the check in next() can have forgotten the id.
        outbox().add(gpx(2), "v", newId = ids(ID_A))
        assertEquals(ID_A, box.next()!!.activityId)
    }

    @Test
    fun aNewCopyUnderTheIdOfAConfirmedWalkIsOfferedAndKept() {
        var fails = true
        val box = outbox(deleteFile = { !fails && it.delete() })
        box.add(gpx(1), "v", newId = ids(ID_A))
        box.delete(ID_A)
        fails = false
        box.add(gpx(2), "v", newId = ids(ID_A))
        assertEquals("<gpx>walk 2</gpx>", box.next()?.gpx)
        assertTrue(box.holds(ID_A))
    }

    @Test
    fun aNewCopyIsKeptAlsoWhenTheFolderSyncAfterItsRenameFails() {
        var fails = true
        var syncFails = false
        val box = outbox(syncDir = { if (syncFails) throw IOException() }, deleteFile = { !fails && it.delete() })
        box.add(gpx(1), "v", newId = ids(ID_A))
        box.delete(ID_A)
        fails = false
        syncFails = true
        assertThrows(IOException::class.java) { box.add(gpx(2), "v", newId = ids(ID_A)) }
        assertEquals("<gpx>walk 2</gpx>", box.next()?.gpx)
        assertTrue(box.holds(ID_A))
    }

    @Test
    fun anAddThatFailsLeavesTheConfirmedCopyUnoffered() {
        val box = outbox(deleteFile = { false })
        box.add(gpx(1), "v", newId = ids(ID_A))
        box.delete(ID_A)
        File(dir, "$ID_A.json.tmp").mkdir()
        assertThrows(IOException::class.java) { box.add(gpx(2), "v", newId = ids(ID_A)) }
        assertNull(box.next())
    }

    @Test
    fun aWalkThatCannotBeReadDoesNotStopTheOnesBehindIt() {
        val box = outbox()
        box.add(gpx(1), "v", newId = ids(ID_A))
        box.add(gpx(2), "v", newId = ids(ID_B))
        // damaged first: writing it changes its time, and the damaged one must be the oldest
        File(dir, "$ID_A.json").writeText("not a message")
        File(dir, "$ID_A.json").setLastModified(1_000_000)
        File(dir, "$ID_B.json").setLastModified(2_000_000)
        assertEquals(ID_B, box.next()!!.activityId)
    }

    @Test
    fun aDamagedOldestWalkDoesNotLetADemotedOneJumpTheFreshOnes() {
        val l = ledger()
        val box = outbox(ledger = l)
        box.add(gpx(1), "v", newId = ids(ID_A))
        box.add(gpx(2), "v", newId = ids(ID_B))
        box.add(gpx(3), "v", newId = ids(ID_C))
        File(dir, "$ID_A.json").writeText("not a message")
        File(dir, "$ID_A.json").setLastModified(1_000_000)
        File(dir, "$ID_B.json").setLastModified(2_000_000)
        File(dir, "$ID_C.json").setLastModified(3_000_000)
        repeat(3) { l.onClosed(unconfirmed(ID_B)) }
        assertEquals(ID_C, box.next()!!.activityId)
    }

    @Test
    fun aFileFiledUnderAnotherIdIsNotOffered() {
        val box = outbox()
        box.add(gpx(), "v", newId = ids(ID_A))
        File(dir, "$ID_A.json").renameTo(File(dir, "$ID_B.json"))
        assertNull(box.next())
    }

    /** Queues two walks and leaves the older one, [ID_A], with its file cut short. */
    private fun cutOldestWalk() {
        val box = outbox()
        box.add(gpx(1), "v", newId = ids(ID_A))
        box.add(gpx(2), "v", newId = ids(ID_B))
        val file = File(dir, "$ID_A.json")
        file.writeBytes(file.readBytes().copyOf(20))
        file.setLastModified(1_000_000)
        File(dir, "$ID_B.json").setLastModified(2_000_000)
    }

    @Test
    fun aCutFileIsCountedAsNotSentLoggedOnceAndKept() {
        cutOldestWalk()
        val cut = File(dir, "$ID_A.json").readBytes()
        val lines = mutableListOf<String>()
        val box = outbox(log = { lines += it })
        repeat(3) { assertEquals(ID_B, box.next()!!.activityId) }
        assertEquals(1, box.asideCount())
        assertEquals(listOf("a queued walk is damaged: ProtocolException"), lines)
        assertArrayEquals(cut, File(dir, "$ID_A.json").readBytes())
    }

    @Test
    fun aWalkFiledUnderAnotherIdIsCountedAsNotSentAndKept() {
        outbox().add(gpx(), "v", newId = ids(ID_A))
        File(dir, "$ID_A.json").renameTo(File(dir, "$ID_B.json"))
        val lines = mutableListOf<String>()
        val box = outbox(log = { lines += it })
        repeat(2) { assertNull(box.next()) }
        assertEquals(1, box.asideCount())
        assertEquals(listOf("a queued walk is damaged: not its own offer"), lines)
        assertTrue(File(dir, "$ID_B.json").isFile)
    }

    @Test
    fun aFileThatHoldsAnotherMessageIsCountedAsNotSent() {
        dir.mkdirs()
        File(dir, "$ID_A.json").writeBytes(Messages.encode(Ping))
        val lines = mutableListOf<String>()
        val box = outbox(log = { lines += it })
        repeat(2) { assertNull(box.next()) }
        assertEquals(1, box.asideCount())
        assertEquals(listOf("a queued walk is damaged: not its own offer"), lines)
        assertArrayEquals(Messages.encode(Ping), File(dir, "$ID_A.json").readBytes())
    }

    @Test
    fun aReadThatThrowsIsLoggedOnceByClassAndNotCounted() {
        outbox().add(gpx(), "v", newId = ids(ID_A))
        var fails = true
        val lines = mutableListOf<String>()
        val box =
            outbox(
                log = { lines += it },
                readFile = { if (fails) throw IOException(it.path) else it.readBytes() },
            )
        repeat(3) { assertNull(box.next()) }
        assertEquals(0, box.asideCount())
        assertEquals(listOf("a queued walk was not read: IOException"), lines)
        fails = false
        assertEquals(ID_A, box.next()!!.activityId)
    }

    @Test
    fun runningOutOfMemoryIsLoggedOnceByClassAndNotCounted() {
        outbox().add(gpx(), "v", newId = ids(ID_A))
        var fails = true
        val lines = mutableListOf<String>()
        val box =
            outbox(
                log = { lines += it },
                readFile = { if (fails) throw OutOfMemoryError(it.path) else it.readBytes() },
            )
        repeat(3) { assertNull(box.next()) }
        assertEquals(0, box.asideCount())
        assertEquals(listOf("a queued walk was not read: OutOfMemoryError"), lines)
        fails = false
        assertEquals(ID_A, box.next()!!.activityId)
    }

    @Test
    fun aWalkThatFirstFailedToReadIsStillLoggedWhenFoundDamaged() {
        cutOldestWalk()
        var fails = true
        val lines = mutableListOf<String>()
        val box =
            outbox(
                log = { lines += it },
                readFile = { if (fails && it.name == "$ID_A.json") throw IOException() else it.readBytes() },
            )
        box.next()
        fails = false
        repeat(2) { box.next() }
        assertEquals(
            listOf("a queued walk was not read: IOException", "a queued walk is damaged: ProtocolException"),
            lines,
        )
        assertEquals(1, box.asideCount())
    }

    @Test
    fun aNewCopyUnderTheIdOfAWalkThatFailedToReadIsLoggedAgain() {
        val lines = mutableListOf<String>()
        val box = outbox(log = { lines += it }, readFile = { throw IOException() })
        box.add(gpx(1), "v", newId = ids(ID_A))
        box.next()
        box.add(gpx(2), "v", newId = ids(ID_A))
        box.next()
        assertEquals(2, lines.size)
    }

    @Test
    fun countingReadsNoWalk() {
        cutOldestWalk()
        var reads = 0
        val box =
            outbox(readFile = {
                reads++
                it.readBytes()
            })
        assertEquals(0, box.asideCount())
        box.queuedCount()
        box.holds(ID_A)
        assertEquals(0, reads)
    }

    @Test
    fun anotherRunLogsADamagedWalkAgain() {
        cutOldestWalk()
        val lines = mutableListOf<String>()
        outbox(log = { lines += it }).next()
        outbox(log = { lines += it }).next()
        assertEquals(2, lines.size)
    }

    @Test
    fun aNewCopyUnderTheIdOfADamagedWalkIsNotCountedAndIsLoggedIfDamagedToo() {
        cutOldestWalk()
        val lines = mutableListOf<String>()
        val box = outbox(log = { lines += it })
        box.next()
        box.add(gpx(3), "v", newId = ids(ID_A))
        assertEquals(0, box.asideCount())
        File(dir, "$ID_A.json").writeText("not a message")
        File(dir, "$ID_A.json").setLastModified(1_000_000)
        box.next()
        assertEquals(2, lines.size)
    }

    @Test
    fun aDamagedWalkThatIsConfirmedIsNoLongerCounted() {
        cutOldestWalk()
        val box = outbox(deleteFile = { false })
        box.next()
        box.delete(ID_A)
        assertEquals(0, box.asideCount())
    }

    @Test
    fun aDamagedWalkThatCannotBeSetAsideIsCountedOnce() {
        cutOldestWalk()
        // a file where the folder for set-aside walks would be, so the move fails
        File(dir, "aside").writeText("")
        val box = outbox()
        box.next()
        box.setAside(ID_A)
        assertEquals(1, box.asideCount())
    }

    @Test
    fun aDamagedWalkWhoseFileIsCertainlyGoneIsNotCounted() {
        cutOldestWalk()
        val box = outbox()
        box.next()
        File(dir, "$ID_A.json").delete()
        assertEquals(0, box.asideCount())
    }

    @Test
    fun aDamagedWalkThatIsRepairedFromOutsideIsOfferedAndNoLongerCounted() {
        cutOldestWalk()
        val box = outbox()
        box.next()
        outbox().add(gpx(3), "v", newId = ids(ID_A))
        File(dir, "$ID_A.json").setLastModified(1_000_000)
        assertEquals(ID_A, box.next()!!.activityId)
        assertEquals(0, box.asideCount())
    }

    @Test
    fun aDamagedWalkWhoseFileCannotBeLookedUpStaysCounted() {
        cutOldestWalk()
        val box = outbox()
        box.next()
        val file = File(dir, "$ID_A.json")
        try {
            dir.setExecutable(false)
            // Root looks it up all the same.
            assumeTrue(!file.exists() && !Files.notExists(file.toPath()))
            assertEquals(1, box.asideCount())
        } finally {
            dir.setExecutable(true)
        }
    }

    @Test
    fun aConfirmedWalkWhoseFileCannotBeLookedUpStaysRemembered() {
        val box = outbox(deleteFile = { false })
        box.add(gpx(), "v", newId = ids(ID_A))
        box.delete(ID_A)
        val file = File(dir, "$ID_A.json")
        try {
            dir.setExecutable(false)
            // Root looks it up all the same.
            assumeTrue(!file.exists() && !Files.notExists(file.toPath()))
            assertNull(box.next())
        } finally {
            dir.setExecutable(true)
        }
        assertNull(box.next())
    }

    @Test
    fun otherFilesInTheDirectoryAreIgnored() {
        val box = outbox()
        box.add(gpx(), "v", newId = ids(ID_A))
        File(dir, "notes.txt").writeText("x")
        File(dir, "$ID_B.json.tmp").writeText("half")
        assertEquals(ID_A, box.next()!!.activityId)
        assertEquals(1, box.queuedCount())
    }

    @Test
    fun aWalkQueuedBeforeARestartIsStillThereAfterIt() {
        outbox().add(gpx(), "v", newId = ids(ID_A))
        assertEquals(ID_A, outbox().next()!!.activityId)
    }

    @Test
    fun theFileHoldsTheWireFormOfTheOfferSoTheLinkCanReadItBack() {
        val box = outbox()
        box.add(gpx(), "v", newId = ids(ID_A))
        val parsed = Messages.parse(File(dir, "$ID_A.json").readBytes())
        assertEquals(box.next(), parsed)
    }

    @Test
    fun theDirectoryEntryIsSyncedAfterEveryWrite() {
        val synced = mutableListOf<File>()
        val box = outbox(syncDir = { synced += it })
        box.add(gpx(1), "v", newId = ids(ID_A))
        synced.clear()
        box.add(gpx(2), "v", newId = ids(ID_B))
        assertEquals(listOf(dir), synced)
    }

    @Test
    fun aWriteThatFailsLeavesNoHalfWrittenWalkAndNothingQueued() {
        val box = outbox()
        // the temporary name is a directory, so the file cannot be created
        dir.mkdirs()
        File(dir, "$ID_A.json.tmp").mkdir()
        assertThrows(IOException::class.java) { box.add(gpx(), "v", newId = ids(ID_A)) }
        assertNull(box.next())
        assertEquals(0, box.queuedCount())
    }

    @Test
    fun aWalkTooBigForOneFrameIsRefusedAndNothingIsQueued() {
        val box = outbox()
        val tooBig = ByteArray(codes.madera.crossfog.link.Framing.MAX_FRAME_BYTES + 1) { 'a'.code.toByte() }
        assertThrows(Exception::class.java) { box.add(tooBig, "v", newId = ids(ID_A)) }
        assertEquals(0, box.queuedCount())
    }

    @Test
    fun settingAsideMovesTheWalkOutOfTheQueueWithoutDeletingIt() {
        val box = outbox()
        box.add(gpx(), "v", newId = ids(ID_A))
        box.setAside(ID_A)
        assertNull(box.next())
        assertEquals(0, box.queuedCount())
        assertEquals(1, box.asideCount())
        assertTrue(File(dir, "aside/$ID_A.json").isFile)
        assertEquals(
            "<gpx>walk 1</gpx>",
            (Messages.parse(File(dir, "aside/$ID_A.json").readBytes()) as codes.madera.crossfog.link.ActivityOffer).gpx,
        )
    }

    @Test
    fun settingAsideAWalkThatIsGoneIsNotAnError() {
        outbox().setAside(ID_A)
        assertEquals(0, outbox().asideCount())
    }

    @Test
    fun aSecondWalkSetAsideUnderTheSameIdKeepsTheLaterCopy() {
        val box = outbox()
        box.add(gpx(1), "v", newId = ids(ID_A))
        box.setAside(ID_A)
        box.add(gpx(2), "v", newId = ids(ID_A))
        box.setAside(ID_A)
        assertEquals(1, box.asideCount())
        assertEquals(
            "<gpx>walk 2</gpx>",
            (Messages.parse(File(dir, "aside/$ID_A.json").readBytes()) as codes.madera.crossfog.link.ActivityOffer).gpx,
        )
    }

    @Test
    fun asideWalksAreNotListedAsQueued() {
        val box = outbox()
        box.add(gpx(1), "v", newId = ids(ID_A))
        box.add(gpx(2), "v", newId = ids(ID_B))
        box.setAside(ID_A)
        assertEquals(1, box.queuedCount())
        assertEquals(ID_B, box.next()!!.activityId)
    }

    @Test
    fun aDemotedWalkIsOfferedAfterTheOthers() {
        val l = ledger()
        val box = outbox(ledger = l)
        box.add(gpx(1), "v", newId = ids(ID_A))
        box.add(gpx(2), "v", newId = ids(ID_B))
        File(dir, "$ID_A.json").setLastModified(1_000_000)
        File(dir, "$ID_B.json").setLastModified(2_000_000)
        repeat(3) { l.onClosed(unconfirmed(ID_A)) }
        assertEquals(ID_B, box.next()!!.activityId)
    }

    @Test
    fun deliveryResetsTheWalksCounts() {
        val l = ledger()
        val box = outbox(ledger = l)
        box.add(gpx(), "v", newId = ids(ID_A))
        repeat(2) { l.onClosed(storeFailed(ID_A)) }
        box.delete(ID_A)
        assertEquals(null, ledgerStore.text?.lines()?.firstOrNull { it.startsWith(ID_A) })
    }

    @Test
    fun aWalkSetAsideAndQueuedAgainStartsWithFreshCounts() {
        val l = ledger()
        val box = outbox(ledger = l)
        val events = WatchLinkEvents(l, box)
        box.add(gpx(1), "v", newId = ids(ID_A))
        repeat(3) { events.closedWith(storeFailed(ID_A)) }
        assertEquals(1, box.asideCount())
        box.add(gpx(2), "v", newId = ids(ID_A))
        repeat(2) { events.closedWith(storeFailed(ID_A)) }
        assertEquals(ID_A, box.next()!!.activityId)
    }
}

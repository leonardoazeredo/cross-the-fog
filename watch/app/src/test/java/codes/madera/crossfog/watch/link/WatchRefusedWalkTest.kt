package codes.madera.crossfog.watch.link

import codes.madera.crossfog.link.ActivityOffer
import codes.madera.crossfog.link.ActivityStored
import codes.madera.crossfog.link.ByteStream
import codes.madera.crossfog.link.Clock
import codes.madera.crossfog.link.CloseInfo
import codes.madera.crossfog.link.CloseReason
import codes.madera.crossfog.link.Framing
import codes.madera.crossfog.link.Hello
import codes.madera.crossfog.link.ItemKind
import codes.madera.crossfog.link.ItemLedger
import codes.madera.crossfog.link.ItemRef
import codes.madera.crossfog.link.ItemRefused
import codes.madera.crossfog.link.LedgerStore
import codes.madera.crossfog.link.LinkEvents
import codes.madera.crossfog.link.Message
import codes.madera.crossfog.link.Messages
import codes.madera.crossfog.link.Refusal
import codes.madera.crossfog.link.RefusalReason
import codes.madera.crossfog.link.RouteOffer
import codes.madera.crossfog.link.SaveResult
import codes.madera.crossfog.link.WatchEndpoint
import codes.madera.crossfog.link.WatchRouteStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeFalse
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * A walk that cannot be moved aside, or cannot be read for lack of memory, with the real `WatchOutbox`,
 * `WatchLinkEvents` and `WatchEndpoint`.
 */
class WatchRefusedWalkTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val ledgerStore = MemoryLedger()
    private val dir get() = File(tmp.root, "outbox")
    private val aside get() = File(dir, "aside")
    private val logged = mutableListOf<String>()
    private var syncFails = false
    private val synced = mutableListOf<File>()

    /** Ids whose read runs out of memory, for as long as they are here. */
    private val tooBig = mutableSetOf<String>()

    /** What every read throws, when set. */
    private var readError: Error? = null

    private fun queued(id: String) = File(dir, "$id.json")

    private fun set(id: String) = File(aside, "$id.json")

    /** A plain file where the aside folder belongs makes every move fail. */
    private fun blockTheMove() {
        dir.mkdirs()
        aside.writeText("x")
    }

    private fun unblockTheMove() = check(aside.delete())

    /** A watch as it starts: a new ledger and outbox over the stored counts and folder. */
    private inner class Watch(
        deleteFile: (File) -> Boolean = File::delete,
        store: LedgerStore = ledgerStore,
    ) {
        val ledger = ItemLedger(store, ItemKind.ACTIVITY)
        val box =
            WatchOutbox(
                dir,
                ledger,
                {
                    synced += it
                    if (syncFails) throw IOException("sync")
                },
                deleteFile,
                { logged += it },
                { file ->
                    readError?.let { throw it }
                    if (file.name.removeSuffix(".json") in tooBig) throw OutOfMemoryError()
                    file.readBytes()
                },
            )
        val events = WatchLinkEvents(ledger, box)

        fun add(
            id: String,
            age: Long,
            gpx: String = "<gpx>$id</gpx>",
        ) {
            box.add(gpx.toByteArray(), "v", newId = { id })
            queued(id).setLastModified(age * 1_000_000)
        }

        /** One session with a phone that refuses the walks in [refuse] and stores the others; the ids offered. */
        fun session(refuse: Set<String> = emptySet()): List<String> {
            val closes = mutableListOf<CloseReason>()
            val watched =
                object : LinkEvents by events {
                    override fun closedWith(info: CloseInfo) {
                        closes += info.reason
                        events.closedWith(info)
                    }
                }
            val out = Out()
            val endpoint = WatchEndpoint(out, zero, noRoutes, box, watched)

            fun feed(message: Message) {
                val bytes = Framing.encode(Messages.encode(message))
                endpoint.onBytes(bytes, 0, bytes.size)
            }
            endpoint.open()
            out.messages()
            feed(Hello(listOf(1)))
            val offered = mutableListOf<String>()
            while (offered.size < 6) {
                val offer = out.messages().filterIsInstance<ActivityOffer>().singleOrNull() ?: break
                val id = offer.activityId
                offered += id
                val refusal = ItemRefused(ItemKind.ACTIVITY, id, RefusalReason.UNREADABLE)
                feed(if (id in refuse) refusal else ActivityStored(id))
            }
            endpoint.onClosed()
            assertEquals(listOf(CloseReason.PEER_CLOSED), closes)
            return offered
        }
    }

    private class Out : ByteStream {
        private val bytes = ByteArrayOutputStream()

        override fun write(bytes: ByteArray) = this.bytes.write(bytes)

        override fun close() = Unit

        fun messages(): List<Message> {
            val input = bytes.toByteArray().inputStream()
            bytes.reset()
            return generateSequence { Framing.readFrame(input) }.map(Messages::parse).toList()
        }
    }

    private val zero =
        object : Clock {
            override fun nowMillis() = 0L
        }

    private val noRoutes =
        object : WatchRouteStore {
            override fun save(offer: RouteOffer): SaveResult = error("no route is sent")
        }

    private fun assertNotSent(
        watch: Watch,
        count: Int,
    ) {
        assertEquals("walks not sent", count, watch.box.asideCount())
    }

    @Test
    fun aRefusedWalkWhoseMoveAlwaysFailsDoesNotHoldUpTheOneBehindIt() {
        blockTheMove()
        val watch = Watch()
        watch.add(ID_A, 1)
        watch.add(ID_B, 2)
        assertEquals(listOf(ID_A, ID_B), watch.session(refuse = setOf(ID_A)))
        assertEquals(emptyList<String>(), watch.session())
        assertEquals(0, watch.box.queuedCount())
        assertNotSent(watch, 1)
        assertTrue("never deleted", queued(ID_A).isFile)
        assertEquals(listOf("a walk could not be set aside"), logged)

        // Memory only: after a restart it is offered once more, refused again and remembered again.
        val restarted = Watch()
        assertNotSent(restarted, 0)
        assertEquals(listOf(ID_A), restarted.session(refuse = setOf(ID_A)))
        assertEquals(emptyList<String>(), restarted.session())
        assertNotSent(restarted, 1)
        assertTrue(queued(ID_A).isFile)
    }

    @Test
    fun theMoveIsTriedAgainAtTheNextOfferAndTheWalkCountsOnceBeforeAndAfter() {
        blockTheMove()
        val watch = Watch()
        watch.add(ID_A, 1)
        watch.box.setAside(ID_A)
        assertNull(watch.box.next())
        assertNotSent(watch, 1)
        unblockTheMove()
        assertNull(watch.box.next())
        assertTrue(set(ID_A).isFile)
        assertFalse(queued(ID_A).exists())
        assertNotSent(watch, 1)
    }

    // The walk is only certain to be found in one of the two after a power loss once both are on the disk.
    @Test
    fun bothFoldersAreSyncedAfterAMoveThatWorked() {
        val watch = Watch()
        watch.add(ID_A, 1)
        synced.clear()
        watch.box.setAside(ID_A)
        assertEquals(listOf(aside, dir), synced)
    }

    @Test
    fun aMoveThatWorkedBeforeTheSyncFailedIsASetAsideThatWorked() {
        val watch = Watch()
        watch.add(ID_A, 1)
        watch.ledger.onClosed(storeFailed(ID_A))
        syncFails = true
        watch.box.setAside(ID_A)
        assertTrue(set(ID_A).isFile)
        assertNotSent(watch, 1)
        assertEquals(emptyList<String>(), logged)
        assertFalse(ledgerStore.text!!.contains(ID_A))
    }

    @Test
    fun aWalkThatCannotBeLookedUpIsRememberedUntilItCanBeMoved() {
        assumeFalse("root searches any folder", System.getProperty("user.name") == "root")
        val watch = Watch()
        watch.add(ID_A, 1)
        check(dir.setExecutable(false))
        try {
            watch.box.setAside(ID_A)
            assertNotSent(watch, 1)
        } finally {
            dir.setExecutable(true)
        }
        assertTrue(queued(ID_A).isFile)
        assertEquals("not offered", 0, watch.box.queuedCount())
        assertNull(watch.box.next())
        assertTrue(set(ID_A).isFile)
        assertNotSent(watch, 1)
    }

    @Test
    fun aWalkThatCannotBeLookedUpIsNotTakenForOneThatIsNotHeld() {
        assumeFalse("root searches any folder", System.getProperty("user.name") == "root")
        val watch = Watch()
        watch.add(ID_A, 1)
        check(dir.setExecutable(false))
        try {
            assertThrows(IOException::class.java) { watch.box.holds(ID_A) }
        } finally {
            dir.setExecutable(true)
        }
        assertTrue(watch.box.holds(ID_A))
    }

    @Test
    fun aWalkSetAsideThatCannotBeLookedUpIsNotTakenForOneThatIsNotHeld() {
        assumeFalse("root searches any folder", System.getProperty("user.name") == "root")
        val watch = Watch()
        watch.add(ID_A, 1)
        watch.box.setAside(ID_A)
        check(aside.setExecutable(false))
        try {
            assertThrows(IOException::class.java) { watch.box.holds(ID_A) }
        } finally {
            aside.setExecutable(true)
        }
        assertTrue(watch.box.holds(ID_A))
    }

    @Test
    fun aFolderUnderAWalksNameIsNotAWalkHeld() {
        check(queued(ID_A).mkdirs())
        assertFalse(Watch().box.holds(ID_A))
    }

    @Test
    fun aNewWalkUnderARememberedIdIsOffered() {
        blockTheMove()
        val watch = Watch()
        watch.add(ID_A, 1)
        watch.box.setAside(ID_A)
        watch.add(ID_A, 1, "<gpx>new</gpx>")
        assertEquals("<gpx>new</gpx>", watch.box.next()?.gpx)
        assertNotSent(watch, 0)
    }

    @Test
    fun aNewWalkUnderARememberedIdIsOfferedAlsoWhenItsSyncFails() {
        blockTheMove()
        val watch = Watch()
        watch.add(ID_A, 1)
        watch.box.setAside(ID_A)
        syncFails = true
        assertThrows(IOException::class.java) { watch.add(ID_A, 1, "<gpx>new</gpx>") }
        syncFails = false
        assertEquals("<gpx>new</gpx>", watch.box.next()?.gpx)
        assertNotSent(watch, 0)
    }

    @Test
    fun anAddThatFailsLeavesTheRefusedWalkRemembered() {
        blockTheMove()
        val watch = Watch()
        watch.add(ID_A, 1)
        watch.box.setAside(ID_A)
        check(File(dir, "$ID_A.json.tmp").mkdir())
        assertThrows(IOException::class.java) { watch.add(ID_A, 1, "<gpx>new</gpx>") }
        assertNull(watch.box.next())
        assertNotSent(watch, 1)
    }

    @Test
    fun aRememberedWalkMovedAsideByHandCountsOnceAndIsForgotten() {
        blockTheMove()
        val watch = Watch()
        watch.add(ID_A, 1)
        watch.box.setAside(ID_A)
        unblockTheMove()
        check(aside.mkdir())
        check(queued(ID_A).renameTo(set(ID_A)))
        assertNotSent(watch, 1)
        assertNull(watch.box.next())
        assertNotSent(watch, 1)
        // Another instance queues the id, so only the retry in next() can have forgotten it.
        Watch().add(ID_A, 1, "<gpx>new</gpx>")
        assertEquals("<gpx>new</gpx>", watch.box.next()?.gpx)
    }

    @Test
    fun aRememberedWalkDeletedByHandIsNoLongerCounted() {
        blockTheMove()
        val watch = Watch()
        watch.add(ID_A, 1)
        watch.box.setAside(ID_A)
        check(queued(ID_A).delete())
        assertNull(watch.box.next())
        assertNotSent(watch, 0)
    }

    @Test
    fun aConfirmationEndsTheMemoryOfARefusedWalk() {
        blockTheMove()
        val watch = Watch()
        watch.add(ID_A, 1)
        watch.box.setAside(ID_A)
        watch.box.delete(ID_A)
        assertFalse(queued(ID_A).exists())
        assertNotSent(watch, 0)
    }

    @Test
    fun aRefusedWalkThatIsConfirmedAndCannotBeDeletedIsNotMovedAside() {
        blockTheMove()
        val watch = Watch(deleteFile = { false })
        watch.add(ID_A, 1)
        watch.box.setAside(ID_A)
        watch.box.delete(ID_A)
        unblockTheMove()
        assertNull(watch.box.next())
        assertTrue(queued(ID_A).isFile)
        assertNotSent(watch, 0)
    }

    @Test
    fun aConfirmedWalkThatCannotBeDeletedIsNotCountedWhenItsMoveFails() {
        blockTheMove()
        val watch = Watch(deleteFile = { false })
        watch.add(ID_A, 1)
        watch.box.delete(ID_A)
        watch.box.setAside(ID_A)
        assertNull(watch.box.next())
        assertNotSent(watch, 0)
        assertTrue(queued(ID_A).isFile)
    }

    @Test
    fun aWalkGivenUpAfterThreeFailuresKeepsItsCountsUntilItIsMoved() {
        blockTheMove()
        val watch = Watch()
        watch.add(ID_A, 1)
        repeat(3) { watch.events.closedWith(storeFailed(ID_A)) }
        assertNull(watch.box.next())
        assertNotSent(watch, 1)

        val restarted = Watch()
        assertEquals(ID_A, restarted.box.next()?.activityId)
        unblockTheMove()
        restarted.events.closedWith(storeFailed(ID_A))
        assertTrue("one more failure is enough", set(ID_A).isFile)
        assertFalse(ledgerStore.text!!.contains(ID_A))
    }

    @Test
    fun aRetryThatWorksForgetsTheCounts() {
        blockTheMove()
        val watch = Watch()
        watch.add(ID_A, 1)
        repeat(3) { watch.events.closedWith(storeFailed(ID_A)) }
        assertTrue(ledgerStore.text!!.contains(ID_A))
        unblockTheMove()
        assertNull(watch.box.next())
        assertFalse(ledgerStore.text!!.contains(ID_A))
    }

    @Test
    fun aWalkThatRunsOutOfMemoryWhenReadLetsTheOneBehindItGoAndIsOfferedLater() {
        val watch = Watch()
        watch.add(ID_A, 1)
        watch.add(ID_B, 2)
        tooBig += ID_A
        assertEquals(ID_B, watch.box.next()?.activityId)
        assertTrue(queued(ID_A).isFile && queued(ID_B).isFile)
        assertEquals(listOf(ID_B), watch.session())
        assertEquals(emptyList<String>(), watch.session())
        assertTrue("kept in the queue", queued(ID_A).isFile)
        assertNotSent(watch, 0)
        assertEquals("a queued walk was not read: OutOfMemoryError", logged.distinct().single())
        tooBig.clear()
        assertEquals(listOf(ID_A), watch.session())
    }

    @Test
    fun anErrorThatIsNoLackOfMemoryGoesOutOfTheRead() {
        val watch = Watch()
        watch.add(ID_A, 1)
        readError = LinkageError()
        assertThrows(LinkageError::class.java) { watch.box.next() }
        assertEquals(emptyList<String>(), logged)
    }

    /** `ItemLedger` is not thread-safe, and the outbox reads it from `next()` and `delete()` under its own monitor. */
    private fun assertWaitsForTheOutbox(
        seed: Boolean,
        call: (WatchLinkEvents) -> Unit,
    ) {
        var wrote = CountDownLatch(1)
        val store =
            object : LedgerStore by ledgerStore {
                override fun write(text: String) {
                    ledgerStore.write(text)
                    wrote.countDown()
                }
            }
        val watch = Watch(store = store)
        watch.add(ID_A, 1)
        if (seed) watch.ledger.onClosed(storeFailed(ID_A))
        wrote = CountDownLatch(1)
        val caller: Thread
        synchronized(watch.box) {
            caller = thread { call(watch.events) }
            // Limited: a call that takes the monitor cannot reach the ledger before this returns.
            assertFalse("wrote without the outbox's monitor", wrote.await(1, TimeUnit.SECONDS))
        }
        caller.join()
        assertEquals("then it writes", 0L, wrote.count)
    }

    @Test
    fun aSessionsEndWaitsForTheOutbox() = assertWaitsForTheOutbox(seed = false) { it.closedWith(storeFailed(ID_A)) }

    @Test
    fun aRefusalIsCountedUnderTheOutboxsMonitor() =
        assertWaitsForTheOutbox(seed = true) {
            it.itemRefused(Refusal(ItemRef(ItemKind.ACTIVITY, ID_A), RefusalReason.UNREADABLE, null))
        }
}

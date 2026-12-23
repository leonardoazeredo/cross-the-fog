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
import codes.madera.crossfog.link.LinkEvents
import codes.madera.crossfog.link.Message
import codes.madera.crossfog.link.Messages
import codes.madera.crossfog.link.RouteOffer
import codes.madera.crossfog.link.SaveResult
import codes.madera.crossfog.link.WatchEndpoint
import codes.madera.crossfog.link.WatchRouteStore
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeFalse
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File

/** A walk the phone confirmed and the watch cannot delete, with the real `WatchOutbox`, `WatchLinkEvents` and `WatchEndpoint`. */
class WatchConfirmedWalkTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val ledgerStore = MemoryLedger()
    private val dir get() = File(tmp.root, "outbox")

    /** What the watch writes, read back as messages. */
    private class Out : ByteStream {
        private val bytes = ByteArrayOutputStream()

        override fun write(bytes: ByteArray) = this.bytes.write(bytes)

        override fun close() = Unit

        fun messages(): List<Message> {
            val input = bytes.toByteArray().inputStream()
            val all = mutableListOf<Message>()
            while (true) all += Messages.parse(Framing.readFrame(input) ?: break)
            bytes.reset()
            return all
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

    /** A watch as it starts: a new ledger and outbox over the stored counts and folder. */
    private inner class Watch(
        deleteFile: ((File) -> Boolean)? = null,
    ) {
        val ledger = ItemLedger(ledgerStore, ItemKind.ACTIVITY)
        val box =
            if (deleteFile == null) WatchOutbox(dir, ledger, {}) else WatchOutbox(dir, ledger, {}, deleteFile)

        /** One session with a phone that stores every walk; the ids offered, cut off after a few for a walk offered forever. */
        fun session(): List<String> {
            val closes = mutableListOf<CloseReason>()
            val real = WatchLinkEvents(ledger, box)
            val events =
                object : LinkEvents by real {
                    override fun closedWith(info: CloseInfo) {
                        closes += info.reason
                        real.closedWith(info)
                    }
                }
            val out = Out()
            val endpoint = WatchEndpoint(out, zero, noRoutes, box, events)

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
                offered += offer.activityId
                feed(ActivityStored(offer.activityId))
            }
            endpoint.onClosed()
            assertEquals(listOf(CloseReason.PEER_CLOSED), closes)
            return offered
        }
    }

    private fun queueTwoWalks() {
        val box = WatchOutbox(dir, ItemLedger(ledgerStore, ItemKind.ACTIVITY), {})
        box.add("<gpx>a</gpx>".toByteArray(), "v", newId = { ID_A })
        box.add("<gpx>b</gpx>".toByteArray(), "v", newId = { ID_B })
        File(dir, "$ID_A.json").setLastModified(1_000_000)
        File(dir, "$ID_B.json").setLastModified(2_000_000)
    }

    @Test
    fun inAFolderThatRefusesEveryWriteTheWalkBehindIsStillSent() {
        queueTwoWalks()
        try {
            dir.setWritable(false)
            // Root writes there all the same.
            assumeFalse(dir.canWrite())
            val watch = Watch()
            assertEquals(listOf(ID_A, ID_B), watch.session())
            assertEquals(emptyList<String>(), watch.session())
            assertEquals(0, watch.box.queuedCount())
            assertEquals(0, watch.box.asideCount())

            val restarted = Watch()
            assertEquals(listOf(ID_A, ID_B), restarted.session())
            assertEquals(emptyList<String>(), restarted.session())
            assertEquals(0, restarted.box.asideCount())
        } finally {
            dir.setWritable(true)
        }
    }

    @Test
    fun aWalkWhoseDeleteAloneFailsIsOfferedOnceAndTheOneBehindItIsSent() {
        queueTwoWalks()
        val deleteAllButA = { file: File -> !file.name.startsWith(ID_A) && file.delete() }
        val watch = Watch(deleteAllButA)
        assertEquals(listOf(ID_A, ID_B), watch.session())
        assertEquals(emptyList<String>(), watch.session())
        assertEquals(0, watch.box.asideCount())
        assertEquals(true, watch.box.holds(ID_A))

        val restarted = Watch(deleteAllButA)
        assertEquals(listOf(ID_A), restarted.session())
        assertEquals(emptyList<String>(), restarted.session())
        assertEquals(0, restarted.box.asideCount())
    }
}

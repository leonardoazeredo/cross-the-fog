package codes.madera.crossfog.watch.link

import codes.madera.crossfog.link.ActivityOffer
import codes.madera.crossfog.link.ActivityOutbox
import codes.madera.crossfog.link.ActivitySink
import codes.madera.crossfog.link.ByteStream
import codes.madera.crossfog.link.Clock
import codes.madera.crossfog.link.CloseReason
import codes.madera.crossfog.link.LinkConfig
import codes.madera.crossfog.link.LinkEvents
import codes.madera.crossfog.link.PhoneRouteStore
import codes.madera.crossfog.link.PinStore
import codes.madera.crossfog.link.RouteOffer
import codes.madera.crossfog.link.SaveResult
import codes.madera.crossfog.link.SecureSession
import codes.madera.crossfog.link.Sessions
import codes.madera.crossfog.link.WatchRouteStore
import codes.madera.crossfog.link.spkiHash
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * What a refusal looks like to the watch's own TLS (Conscrypt) with Keystore keys. Both ends run here, joined in
 * memory, and neither is told when the other closes: what an end hears, it heard from an alert.
 */
class WatchTlsRefusalTest {
    private val aliases = listOf("crossfog.link.test.refusal.phone", "crossfog.link.test.refusal.watch")
    private val phone by lazy { WatchKeystoreIdentity.loadOrCreate(aliases[0]) }
    private val watch by lazy { WatchKeystoreIdentity.loadOrCreate(aliases[1]) }
    private val clock =
        object : Clock {
            override fun nowMillis() = 0L
        }

    @After
    fun cleanUp() = aliases.forEach { WatchKeystoreIdentity.delete(it) }

    @Test
    fun aWatchThePhoneDoesNotPinReadsThePhonesAlert() {
        val (phoneEnds, watchEnds) = ends(phonePins = Pins(NOBODY), watchPins = Pins(phone.spkiHash()))
        assertEquals(listOf(CloseReason.TLS_FAILED), phoneEnds)
        assertEquals(listOf(CloseReason.TLS_REFUSED), watchEnds)
    }

    @Test
    fun aPhoneTheWatchDoesNotPinReadsTheWatchsAlert() {
        val (phoneEnds, watchEnds) = ends(phonePins = Pins(watch.spkiHash()), watchPins = Pins(NOBODY))
        assertEquals(listOf(CloseReason.TLS_FAILED), watchEnds)
        assertEquals(listOf(CloseReason.TLS_FAILED), phoneEnds)
    }

    /** Runs a normal session until neither end writes any more; why each closed, the phone first. */
    private fun ends(
        phonePins: PinStore,
        watchPins: PinStore,
    ): Pair<List<CloseReason>, List<CloseReason>> {
        val phoneOut = Pipe()
        val watchOut = Pipe()
        val phoneEvents = Events()
        val watchEvents = Events()
        val phoneSession = Sessions.normalPhone(phoneOut, phone, phonePins, NoRoutes, NoWalks, clock, LinkConfig(), phoneEvents)
        val watchSession = Sessions.normalWatch(watchOut, watch, watchPins, NoRoutes, NoWalks, clock, LinkConfig(), watchEvents)
        phoneSession.open()
        watchSession.open()
        repeat(100) {
            val moved = phoneOut.moveTo(watchSession) or watchOut.moveTo(phoneSession)
            if (!moved) return phoneEvents.ends to watchEvents.ends
        }
        error("did not settle")
    }

    private class Pins(
        private val pin: ByteArray,
    ) : PinStore {
        override fun get() = pin

        override fun put(pin: ByteArray) = error("nothing pairs here")

        override fun clear() = error("nothing pairs here")

        override fun clearIfStale(keyIsGone: () -> Boolean) = error("nothing pairs here")
    }

    private class Pipe : ByteStream {
        private val queue = ArrayDeque<ByteArray>()

        override fun write(bytes: ByteArray) {
            queue.addLast(bytes)
        }

        override fun close() = Unit

        fun moveTo(session: SecureSession): Boolean {
            val any = queue.isNotEmpty()
            while (queue.isNotEmpty()) queue.removeFirst().let { session.onBytes(it, 0, it.size) }
            return any
        }
    }

    private class Events : LinkEvents {
        val ends = mutableListOf<CloseReason>()

        override fun ready() = error("neither end may get this far")

        override fun closed(
            reason: CloseReason,
            itemId: String?,
        ) {
            ends += reason
        }
    }

    private object NoRoutes : PhoneRouteStore, WatchRouteStore {
        override fun nextQueued(): RouteOffer? = null

        override fun markDelivered(
            routeId: String,
            revision: String,
        ): Boolean = error("no route is sent")

        override fun save(offer: RouteOffer): SaveResult = error("no route is sent")
    }

    private object NoWalks : ActivityOutbox, ActivitySink {
        override fun next(): ActivityOffer? = null

        override fun delete(activityId: String) = error("no walk is sent")

        override fun store(offer: ActivityOffer): SaveResult = error("no walk is sent")
    }

    private companion object {
        val NOBODY = ByteArray(32)
    }
}

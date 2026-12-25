package codes.madera.crossfog.watch.link

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import androidx.test.platform.app.InstrumentationRegistry
import codes.madera.crossfog.link.ActivityOutbox
import codes.madera.crossfog.link.ByteStream
import codes.madera.crossfog.link.CloseInfo
import codes.madera.crossfog.link.CloseReason
import codes.madera.crossfog.link.LinkConfig
import codes.madera.crossfog.link.LinkEvents
import codes.madera.crossfog.link.PinStore
import codes.madera.crossfog.link.RouteOffer
import codes.madera.crossfog.link.SecureSession
import codes.madera.crossfog.link.SessionDriver
import codes.madera.crossfog.link.Sessions
import codes.madera.crossfog.link.WatchRouteStore
import codes.madera.crossfog.watch.data.repository.GpxRepositoryImpl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * The watch's half of a run between two emulators: it pairs with the phone, then has one normal session with a
 * route and a walk, over the real stores and a real Keystore identity. `link/emulator-run.sh` starts it beside the
 * phone's half and joins them; in any other run it is skipped, for want of a phone.
 *
 * What fails is said in fixed words and class names: an exception's own text can hold an address, and the QR text,
 * which holds the pairing code, goes out as a file so that it is in no command line or log.
 */
class LinkEmulatorRunTest {
    private val args = InstrumentationRegistry.getArguments()
    private val app: Context = InstrumentationRegistry.getInstrumentation().targetContext
    private val dir = File(app.filesDir, "link-emulator-run")
    private val alias = "crossfog.link.test.emulator-run"
    private val clock = ElapsedClock
    private val config = LinkConfig()

    /** The app's context with every folder and preference file the link uses moved to the test's own. */
    private inner class OwnFolders : ContextWrapper(app) {
        override fun getApplicationContext(): Context = this

        override fun getDir(
            name: String,
            mode: Int,
        ): File = File(dir, name).also { it.mkdirs() }

        override fun getCacheDir(): File = getDir("cache", MODE_PRIVATE)

        override fun getSharedPreferences(
            name: String,
            mode: Int,
        ): SharedPreferences = app.getSharedPreferences(PREFS_PREFIX + name, mode)
    }

    @Test
    fun theWatchPairsThenCarriesARouteAndAWalk() {
        val mode = args.getString("linkEmulatorRun")
        assumeTrue("only link/emulator-run.sh runs this", mode != null)
        when (mode) {
            "check" -> {
                assertNothingIsLeft()
            }

            "clean" -> {
                clean()
                assertNothingIsLeft()
            }

            else -> {
                val failed =
                    runCatching {
                        clean()
                        run()
                    }.exceptionOrNull()
                val notCleaned = runCatching { clean() }.exceptionOrNull()
                // The run's own failure is the news; the script checks what is left either way.
                (failed ?: notCleaned)?.let { throw inFixedWords(it) }
            }
        }
    }

    private fun run() {
        check(dir.mkdirs()) { "no folder" }
        val context = OwnFolders()
        val pins = FilePinStore(context.getDir(WatchLinkNames.LINK_DIR, Context.MODE_PRIVATE), ::fsyncDirectory)
        pair(pins)
        assertTrue("no phone is pinned", pins.get() != null)
        // The pairing made it.
        val identity = WatchKeystoreIdentity.load(alias)

        val link = createWatchLink(context, GpxRepositoryImpl(context), onRouteSaved = {})
        link.outbox.add(track("walk").toByteArray(), "emulator-run") { WALK_ID }
        val confirmed = CountDownLatch(1)
        val saved = CountDownLatch(1)
        // Counted once the real store has returned.
        val outbox =
            object : ActivityOutbox by link.outbox {
                override fun delete(activityId: String) = link.outbox.delete(activityId).also { confirmed.countDown() }
            }
        val routes =
            object : WatchRouteStore {
                override fun save(offer: RouteOffer) = link.routes.save(offer).also { saved.countDown() }
            }
        awaitFile("dial")
        val session =
            Link(Socket().apply { connect(InetSocketAddress(HOST, port("linkPhoneForward")), WAIT_MS) }) { raw, events ->
                Sessions.normalWatch(raw, identity, pins, routes, outbox, clock, config, Both(link.events, events))
            }
        session.await(confirmed, "the walk was not confirmed")
        session.await(saved, "the route was not saved")
        assertEquals(CloseReason.PEER_CLOSED, session.end("the session"))

        assertEquals("walks still queued", 0, link.outbox.queuedCount())
        assertEquals("walks set aside", 0, link.outbox.asideCount())
        assertFalse("the confirmed walk's file is still there", link.outbox.holds(WALK_ID))
        val route = File(context.getDir("gpx", Context.MODE_PRIVATE), "${WatchLinkNames.ROUTE_FILE_PREFIX}$ROUTE_ID.gpx")
        assertTrue("the saved route is not the one the phone sent", route.isFile && route.readText() == track("route"))
    }

    /** Through the app's own [WatchPairing], but for the network: an emulator is reached only through `adb forward`. */
    private fun pair(pins: PinStore) {
        val logged = CopyOnWriteArrayList<String>()
        val pairing =
            WatchPairing(
                pins = { pins },
                identity =
                    LinkIdentity(
                        isPresent = { WatchKeystoreIdentity.exists(alias) },
                        load = { WatchKeystoreIdentity.load(alias) },
                        make = { WatchKeystoreIdentity.loadOrCreate(alias) },
                        replace = { WatchKeystoreIdentity.replace(alias) },
                    ),
                requestWifi = { _, _ -> Loopback },
                phoneReplaced = {},
                clock = clock,
                log = { logged += it },
                listen = { ServerSocket(port("linkWatchPort"), 4, it) },
                hint = { "tcp:$HOST:${port("linkWatchForward")}" },
            )
        pairing.open()
        try {
            val shown = awaitPairing(pairing, "a code", logged) { it as? PairingState.Showing }
            // Whole when the script sees it: its name is what says this half listens.
            val file = File(dir, "qr.tmp").apply { writeText(shown.code.text) }
            check(file.renameTo(File(dir, "qr"))) { "no QR file" }
            awaitPairing(pairing, "a phone", logged) { state -> state.takeIf { it == PairingState.Pairing || it is PairingState.Ended } }
            File(dir, "qr").delete()
            val end = awaitPairing(pairing, "its end", logged) { it as? PairingState.Ended }
            assertEquals(PairingState.Paired, end)
            // It says so once the driver has ended.
            awaitPairing(pairing, "the end of its driver", logged) { logged.firstOrNull { line -> line == "pairing ended: Paired" } }
            assertEquals("pairing: $logged", 1, logged.size)
        } finally {
            pairing.leave()
        }
    }

    /** What [pick] finds in the state, or a failure at once when the attempt has ended without it. */
    private fun <T : Any> awaitPairing(
        pairing: WatchPairing,
        what: String,
        logged: List<String>,
        pick: (PairingState) -> T?,
    ): T {
        val until = clock.nowMillis() + WAIT_MS
        while (true) {
            val state = pairing.state.value
            pick(state)?.let { return it }
            assertTrue("pairing: no $what: $state $logged", state !is PairingState.Ended || state == PairingState.Paired)
            assertTrue("pairing: no $what in time: $state $logged", clock.nowMillis() < until)
            Thread.sleep(POLL_MS)
        }
    }

    private object Loopback : PairingWifi {
        override fun await() = InetAddress.getByName(LOOPBACK) as Inet4Address

        override fun cancel() = Unit

        override fun release() = Unit
    }

    private fun port(name: String) = checkNotNull(args.getString(name)).toInt()

    private fun awaitFile(name: String) {
        val until = clock.nowMillis() + WAIT_MS
        while (!File(dir, name).isFile) {
            assertTrue("the script never said $name", clock.nowMillis() < until)
            Thread.sleep(POLL_MS)
        }
    }

    /** One session on [socket], from its start to the end of its driver. */
    private inner class Link(
        socket: Socket,
        make: (ByteStream, LinkEvents) -> SecureSession,
    ) : LinkEvents {
        private val ended = CountDownLatch(1)

        @Volatile private var reason: CloseReason? = null
        private val thrown = CopyOnWriteArrayList<String>()
        private val driver =
            SessionDriver(
                socket.getInputStream(),
                socket.getOutputStream(),
                socket::shutdownOutput,
                socket::close,
                clock,
                config,
                log = { thrown += it },
                onEnd = ended::countDown,
            ) { make(it, this) }

        init {
            driver.start()
        }

        override fun ready() = Unit

        override fun closed(
            reason: CloseReason,
            itemId: String?,
        ) {
            this.reason = reason
        }

        /** Waits for [latch], or fails at once when the session has ended without it. */
        fun await(
            latch: CountDownLatch,
            otherwise: String,
        ) {
            val until = clock.nowMillis() + WAIT_MS
            while (!latch.await(POLL_MS, TimeUnit.MILLISECONDS)) {
                // The end may have come between the two looks.
                assertTrue("$otherwise; the session ended $reason $thrown", ended.count > 0 || latch.count == 0L)
                assertTrue("$otherwise in time", clock.nowMillis() < until)
            }
        }

        fun end(what: String): CloseReason? {
            assertTrue("$what did not end", ended.await(WAIT_MS.toLong(), TimeUnit.MILLISECONDS))
            assertTrue("$what: $thrown", thrown.isEmpty())
            return reason
        }
    }

    /** The app's own handling of an end, and this test's. */
    private class Both(
        private val app: LinkEvents,
        private val test: LinkEvents,
    ) : LinkEvents by app {
        override fun closedWith(info: CloseInfo) {
            app.closedWith(info)
            test.closedWith(info)
        }
    }

    private fun prefsFiles() = File(app.dataDir, "shared_prefs").list().orEmpty().filter { it.startsWith(PREFS_PREFIX) }

    private fun clean() {
        dir.deleteRecursively()
        prefsFiles().forEach { app.deleteSharedPreferences(it.removeSuffix(".xml")) }
        WatchKeystoreIdentity.delete(alias)
    }

    private fun assertNothingIsLeft() {
        assertFalse("the folder is left", dir.exists())
        assertTrue("preferences are left", prefsFiles().isEmpty())
        assertFalse("the identity is left", WatchKeystoreIdentity.exists(alias))
    }

    private fun inFixedWords(thrown: Throwable): Throwable {
        if (thrown is AssertionError) return thrown
        val where = thrown.stackTrace.firstOrNull { it.className.startsWith(LinkEmulatorRunTest::class.java.name) }?.lineNumber
        return AssertionError("${thrown.javaClass.simpleName} at line $where")
    }

    private companion object {
        const val WAIT_MS = 60_000
        const val POLL_MS = 50L
        const val LOOPBACK = "127.0.0.1"

        /** The host machine as an emulator sees it. */
        const val HOST = "10.0.2.2"
        const val PREFS_PREFIX = "link-emulator-run."

        // Made up, and the same in the phone's half (its LinkEmulatorRunTest).
        const val ROUTE_ID = "11111111-1111-4111-8111-111111111471"
        const val WALK_ID = "22222222-2222-4222-8222-222222222471"

        /** A line of points in the sea off Null Island, long enough to take several TLS records. */
        fun track(name: String) =
            buildString {
                append("<gpx version='1.1'><trk><name>$name</name><trkseg>")
                for (i in 100..999) append("<trkpt lat='0.0$i' lon='0.0$i'><ele>1.0</ele></trkpt>")
                append("</trkseg></trk></gpx>")
            }
    }
}

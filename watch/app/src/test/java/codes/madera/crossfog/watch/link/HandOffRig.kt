package codes.madera.crossfog.watch.link

import codes.madera.crossfog.link.ActivityOffer
import codes.madera.crossfog.link.ActivitySink
import codes.madera.crossfog.link.ByteStream
import codes.madera.crossfog.link.Clock
import codes.madera.crossfog.link.CloseInfo
import codes.madera.crossfog.link.CloseReason
import codes.madera.crossfog.link.Identity
import codes.madera.crossfog.link.ItemKind
import codes.madera.crossfog.link.ItemLedger
import codes.madera.crossfog.link.ItemRefusedException
import codes.madera.crossfog.link.LedgerStore
import codes.madera.crossfog.link.LinkConfig
import codes.madera.crossfog.link.LinkEvents
import codes.madera.crossfog.link.PhoneRouteStore
import codes.madera.crossfog.link.PinStore
import codes.madera.crossfog.link.Refusal
import codes.madera.crossfog.link.RefusalReason
import codes.madera.crossfog.link.RouteOffer
import codes.madera.crossfog.link.SaveResult
import codes.madera.crossfog.link.SessionDriver
import codes.madera.crossfog.link.Sessions
import codes.madera.crossfog.link.spkiHash
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.rules.ExternalResource
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.FilterInputStream
import java.io.FilterOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.ConnectException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketAddress
import java.nio.file.Files
import java.security.KeyStore
import java.security.PrivateKey
import java.security.cert.X509Certificate
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread

/** The bound on every wait: far over what any test needs on a loaded machine. */
private const val WAIT_S = 20L

/** Limits no test reaches unless it moves its clock. */
internal val PATIENT = LinkConfig(60_000, 60_000, 60_000, silenceTimeoutMs = 60_000, closeTimeoutMs = 60_000)

/** The length of a walk that is far more than what the sockets take without a reader, also where they grow. A frame holds it. */
internal const val LONG_WALK = 14_000_000

internal val LOOPBACK: InetAddress = InetAddress.getByName("127.0.0.1")

internal fun CountDownLatch.within(what: String) {
    assertTrue("$what did not happen in $WAIT_S s", await(WAIT_S, TimeUnit.SECONDS))
}

internal fun eventually(
    what: String,
    condition: () -> Boolean,
) {
    val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_S)
    while (!condition()) {
        if (System.nanoTime() > until) throw AssertionError("$what did not happen in $WAIT_S s")
        Thread.sleep(2)
    }
}

/** P-256 identities made by the JDK's `keytool` at test time, so no key is committed. Each is made once per run. */
internal object HandOffKeys {
    private const val PASS = "changeit"
    private val dir =
        Files.createTempDirectory("hand-off-keys").toFile().also { d ->
            Runtime.getRuntime().addShutdownHook(Thread { d.deleteRecursively() })
        }

    val watch by lazy { make("watch") }
    val phone by lazy { make("phone") }
    val other by lazy { make("other") }

    private fun make(name: String): Identity {
        val file = File(dir, "$name.p12")
        val options =
            "-genkeypair -alias $name -dname CN=$name -keyalg EC -keysize 256 -validity 36500 " +
                "-storetype PKCS12 -storepass $PASS -keypass $PASS"
        val keytool = File(System.getProperty("java.home"), "bin/keytool").path
        val command = listOf(keytool) + options.split(' ') + listOf("-keystore", file.path)
        val process = ProcessBuilder(command).redirectErrorStream(true).start()
        process.inputStream.readBytes()
        check(process.waitFor(60, TimeUnit.SECONDS) && process.exitValue() == 0) { "keytool failed" }
        val keys = KeyStore.getInstance("PKCS12").apply { file.inputStream().use { load(it, PASS.toCharArray()) } }
        return object : Identity {
            override val chain = keys.getCertificateChain(name).map { it as X509Certificate }
            override val key = keys.getKey(name, PASS.toCharArray()) as PrivateKey
        }
    }
}

/** Stands still unless a test or a fake moves it. */
internal class ManualClock : Clock {
    private val now = AtomicLong(1_000_000)

    /** Before each look at it, on the thread that looks. */
    @Volatile var onRead: () -> Unit = {}

    override fun nowMillis(): Long {
        onRead()
        return now.get()
    }

    fun move(ms: Long) {
        now.addAndGet(ms)
    }
}

internal object RealClock : Clock {
    override fun nowMillis() = System.nanoTime() / 1_000_000
}

/**
 * The only client socket of these tests. Whatever broken code makes of an address, no test may reach out of this
 * machine.
 */
internal open class LoopbackSocket : Socket() {
    override fun connect(
        endpoint: SocketAddress,
        timeout: Int,
    ) {
        val address = (endpoint as InetSocketAddress).address
        if (address == null || !address.isLoopbackAddress) throw IOException("not a loopback address")
        super.connect(endpoint, timeout)
    }
}

/** The lines that end an attempt, but for the one that is the class of what was thrown. */
private val END_LINES =
    (listOf("stopped", "left", "network lost", "no Wi-Fi", "nothing found") + CloseReason.entries.map { "closed $it" })
        .map { "hand-off: $it" }

/** A place where a thread is held until the test lets it go. */
internal class Gate {
    private val arrived = CountDownLatch(1)
    private val opened = CountDownLatch(1)

    fun hold() {
        arrived.countDown()
        opened.within("the opening of a gate")
    }

    fun awaitArrival(what: String) = arrived.within(what)

    fun open() = opened.countDown()
}

/**
 * Listens on 127.0.0.1 and gives each connection to [serve], one after the other. By itself it is a host that says
 * nothing.
 */
internal open class TestHost(
    private val serve: (Socket) -> Unit = {},
) : AutoCloseable {
    private val server = ServerSocket(0, 50, LOOPBACK)
    private val open = CopyOnWriteArrayList<Socket>()

    @Volatile private var closing = false
    val address = InetSocketAddress(LOOPBACK, server.localPort)
    val accepted get() = open.size
    private val acceptor =
        thread(name = "test-host", isDaemon = true) {
            while (true) {
                val socket = server.accept()
                open += socket
                if (closing) break
                // A peer cut off by the test is no failure of its own.
                runCatching { serve(socket) }
            }
        }

    override fun close() {
        closing = true
        open.forEach { it.close() }
        // Ends the accept. Closing the server under it instead can hang for minutes in the kernel on macOS.
        LoopbackSocket().use { it.connect(address, 0) }
        acceptor.join(TimeUnit.SECONDS.toMillis(WAIT_S))
        assertFalse("the host still runs", acceptor.isAlive)
        open.forEach { it.close() }
        server.close()
    }
}

/** A phone's end of normal sessions, for real. It trusts the watch, whatever the watch thinks of its [identity]. */
internal class TestPhone(
    identity: Identity = HandOffKeys.phone,
) : AutoCloseable {
    val routes = CopyOnWriteArrayList<RouteOffer>()

    /** The walks stored, in order. */
    val stored = CopyOnWriteArrayList<String>()
    val refused = CopyOnWriteArrayList<String>()
    val sessions = AtomicInteger()

    /** What the phone's events hear. */
    val refusals = CopyOnWriteArrayList<Refusal>()
    val ends = CopyOnWriteArrayList<CloseInfo>()

    /** As a walk arrives, before it is stored. */
    @Volatile var onStore: (String) -> Unit = {}

    /** Before the phone ends its output, for which the watch's driver waits. */
    @Volatile var beforeEnd: () -> Unit = {}

    /** Before the read that follows so many bytes of a session, and only that one. */
    @Volatile private var stall: Pair<Int, Gate>? = null

    fun stallAt(
        bytes: Int,
        gate: Gate,
    ) {
        stall = bytes to gate
    }

    private inner class Input(
        socket: Socket,
    ) : FilterInputStream(socket.getInputStream()) {
        private var taken = 0

        override fun read(
            b: ByteArray,
            off: Int,
            len: Int,
        ): Int {
            stall?.takeIf { taken >= it.first }?.let {
                stall = null
                it.second.hold()
            }
            return super.read(b, off, len).also { taken += it }
        }
    }

    @Volatile private var driver: SessionDriver? = null
    private val stores =
        object : PinStore, PhoneRouteStore, ActivitySink {
            override fun get() = HandOffKeys.watch.spkiHash()

            override fun put(pin: ByteArray) = error("not here")

            override fun clear() = error("not here")

            override fun clearIfStale(keyIsGone: () -> Boolean) = error("not here")

            override fun nextQueued() = routes.firstOrNull()

            override fun markDelivered(
                routeId: String,
                revision: String,
            ) = routes.removeIf { it.routeId == routeId && it.revision == revision }

            override fun store(offer: ActivityOffer): SaveResult {
                onStore(offer.activityId)
                if (offer.activityId in refused) throw ItemRefusedException(RefusalReason.UNREADABLE)
                stored += offer.activityId
                return SaveResult.SAVED
            }
        }
    private val events =
        object : LinkEvents {
            override fun ready() {
                sessions.incrementAndGet()
            }

            override fun closed(
                reason: CloseReason,
                itemId: String?,
            ) = Unit

            override fun closedWith(info: CloseInfo) {
                ends += info
            }

            override fun itemRefused(refusal: Refusal) {
                refusals += refusal
            }
        }
    private val host =
        TestHost { socket ->
            val ended = CountDownLatch(1)
            val endOutput = {
                beforeEnd()
                socket.shutdownOutput()
            }
            val session =
                SessionDriver(
                    Input(socket),
                    socket.getOutputStream(),
                    endOutput,
                    socket::close,
                    RealClock,
                    PATIENT,
                    {},
                    ended::countDown,
                ) { raw ->
                    Sessions.normalPhone(raw, identity, stores, stores, stores, RealClock, PATIENT, events)
                }
            // Before it runs: a test may hang up as soon as the session has stored a walk.
            driver = session
            session.start()
            ended.await(WAIT_S, TimeUnit.SECONDS)
        }
    val address get() = host.address

    fun hangUp() = driver!!.close()

    override fun close() = host.close()
}

/**
 * A [WatchHandOff] over a real [WatchLink] and fake parts. Every call it makes is a named step, at which a test can do
 * something: `at["await"] = { ... }`. [close] stops it, so every test is also one of a stop in the state it leaves, and
 * checks what holds after every one: each part taken was given back once and the wake lock last, with no socket open;
 * no thread is left; nothing was called under the lock; no attempt is said to look for the phone; each attempt of a
 * paired watch has its one end line, and no line says more than a fixed word or a class name.
 *
 * @param inFront whether the app is in front as the test begins. An opening during a recording does no more than that.
 */
internal class HandOffRig(
    dir: File,
    val clock: Clock = ManualClock(),
    config: LinkConfig = PATIENT,
    inFront: Boolean = true,
) : AutoCloseable {
    val steps = CopyOnWriteArrayList<String>()
    val at = ConcurrentHashMap<String, () -> Unit>()
    val logged = CopyOnWriteArrayList<String>()

    /** Without the driver's, which has one for each stream that is cut off under it. */
    val loggedByHandOff get() = logged.filter { it.startsWith("hand-off") }
    val requests = CopyOnWriteArrayList<FakeRequest>()
    val runs = CopyOnWriteArrayList<FakeDiscovery>()
    val sockets = CopyOnWriteArrayList<HookedSocket>()

    /** Each address dialled, and each limit a wait was given. */
    val dialled = CopyOnWriteArrayList<InetSocketAddress>()
    val limits = CopyOnWriteArrayList<Pair<String, Long>>()
    val savedRoutes = CopyOnWriteArrayList<String>()
    val reasons = CopyOnWriteArrayList<CloseInfo>()

    /** Each text the ledger wrote: a confirmation wipes a count, so the last text would not show one. */
    val ledgerTexts = CopyOnWriteArrayList<String>()

    @Volatile var hasKey = true

    @Volatile var hasWifi = true

    /** When Android says that there is none, if not at the limit. */
    @Volatile var noWifiAfterMs: Long? = null

    @Volatile var isRecording = false

    @Volatile var address: InetSocketAddress? = null
    val stored = CopyOnWriteArrayList<InetSocketAddress>()

    @Volatile var canReadPin = true

    /** What discovery is still to find. With nothing left it moves the clock by the limit it was given. */
    val found = CopyOnWriteArrayList<InetSocketAddress>()
    val refusing = CopyOnWriteArrayList<InetSocketAddress>()

    /** In each `cancel`, once it has ended the wait. */
    @Volatile var onCancel: () -> Unit = {}

    /** After each line. */
    @Volatile var onLog: () -> Unit = {}

    /** A read waits until so many bytes are there, so that what the phone wrote in pieces arrives as one. */
    @Volatile var gather = 0

    /** Reads of a walk's file for which there is no memory. */
    @Volatile var unreadable = false
    private val faults = CopyOnWriteArrayList<String>()
    private val threads = CopyOnWriteArrayList<Thread>()
    private val gates = CopyOnWriteArrayList<Gate>()

    fun step(name: String) {
        if (handOff.lock.isHeldByCurrentThread) faults += "$name under the lock"
        steps += name
        at[name]?.invoke()
    }

    /** A part that is given back: once, and with every socket closed. The wake lock comes after all the others. */
    private inner class Hold(
        private val name: String,
    ) {
        private val held = AtomicInteger()

        fun take() {
            step("+$name")
            held.incrementAndGet()
        }

        fun giveBack() {
            if (held.decrementAndGet() != 0) faults += "$name given back and not held"
            val isLate = name == "net" || name == "wake"
            if (isLate && sockets.any { !it.isClosed }) faults += "$name given back with a socket open"
            if (name == "wake" && holds.any { it !== this && it.isHeld }) faults += "the wake lock is not the last"
            step("-$name")
        }

        val isHeld get() = held.get() != 0
    }

    private val wake = Hold("wake")
    private val net = Hold("net")
    private val multicast = Hold("multi")
    private val discovery = Hold("disc")
    private val holds = listOf(wake, net, multicast, discovery)

    private fun lockOf(hold: Hold) =
        object : HeldLock {
            override fun acquire() = hold.take()

            override fun release() = hold.giveBack()
        }

    inner class FakeRequest(
        private val limitMs: Int,
        val onLost: () -> Unit,
    ) : WifiRequest {
        val cancelled = CountDownLatch(1)

        override fun await(): WifiNetwork? {
            limits += "await" to limitMs.toLong()
            val until = clock.nowMillis() + (noWifiAfterMs ?: limitMs.toLong())
            step("await")
            // The test may have moved the clock meanwhile, or ended the wait.
            if (!hasWifi && cancelled.count != 0L) (clock as ManualClock).move(until - clock.nowMillis())
            return if (hasWifi) network else null
        }

        override fun cancel() = cancelled.countDown().also { noted("cancel await") }.also { onCancel() }

        override fun release() = net.giveBack()
    }

    private val network =
        object : WifiNetwork {
            override fun newSocket(): Socket {
                step("socket")
                // The question makes the descriptor. Without it Java 17 can leave the socket open after a close.
                return HookedSocket().also { it.reuseAddress }.also { sockets += it }
            }

            override fun discover(): Discovery {
                discovery.take()
                return FakeDiscovery().also { runs += it }
            }
        }

    inner class FakeDiscovery : Discovery {
        val cancelled = CountDownLatch(1)

        override fun next(limitMs: Long): InetSocketAddress? {
            limits += "next" to limitMs
            step("next")
            if (found.isEmpty() && cancelled.count != 0L) (clock as ManualClock).move(limitMs)
            return found.removeFirstOrNull()
        }

        override fun cancel() = cancelled.countDown().also { noted("cancel next") }.also { onCancel() }

        override fun stop() = discovery.giveBack()
    }

    inner class HookedSocket : LoopbackSocket() {
        val closed = CountDownLatch(1)

        /** Whether the close that counted, the first, was a reset. */
        @Volatile var wasReset = false

        /** How many bytes it was given. */
        val written = AtomicInteger()

        override fun connect(
            endpoint: SocketAddress,
            timeout: Int,
        ) {
            limits += "dial" to timeout.toLong()
            dialled += endpoint as InetSocketAddress
            step("dial")
            if (endpoint in refusing) throw ConnectException("refused by $endpoint")
            super.connect(endpoint, timeout)
        }

        override fun getInputStream(): InputStream {
            step("streams")
            return object : FilterInputStream(super.getInputStream()) {
                override fun read(
                    b: ByteArray,
                    off: Int,
                    len: Int,
                ): Int {
                    eventually("$gather bytes to read at once") { `in`.available() >= gather }
                    return super.read(b, off, len)
                }
            }
        }

        override fun getOutputStream(): OutputStream =
            object : FilterOutputStream(super.getOutputStream()) {
                override fun write(
                    b: ByteArray,
                    off: Int,
                    len: Int,
                ) {
                    written.addAndGet(len)
                    out.write(b, off, len)
                }
            }

        override fun close() {
            noted("close")
            // A socket that is closed has no such option any more.
            if (runCatching { soLinger == 0 }.getOrDefault(false)) wasReset = true
            super.close()
            closed.countDown()
        }
    }

    /** Not a step: it can come from the test's own thread at any time. */
    private fun noted(what: String) {
        if (handOff.lock.isHeldByCurrentThread) faults += "$what under the lock"
    }

    private val filePins = FilePinStore(File(dir, "link"), {})
    private val ledger =
        ItemLedger(
            object : LedgerStore {
                override fun read(): String? = null

                override fun write(text: String) {
                    ledgerTexts += text
                }
            },
            ItemKind.ACTIVITY,
        )
    val link =
        WatchLink(
            outbox =
                WatchOutbox(
                    File(dir, "outbox"),
                    ledger,
                    {},
                    readFile = {
                        step("read")
                        if (unreadable) throw IOException("damaged")
                        it.readBytes()
                    },
                ),
            ledger = ledger,
            routes =
                WatchRoutes(
                    MemoryIndex(),
                    write = { name, bytes ->
                        savedRoutes += name
                        sha256Hex(bytes)
                    },
                    fileExists = { false },
                    isReadable = { true },
                    onSaved = {},
                    log = {},
                ),
            pins =
                object : PinStore by filePins {
                    override fun get(): ByteArray? {
                        check(canReadPin)
                        val pin = filePins.get()
                        // The session's look at it, in the handshake. The status looks too.
                        if (Thread.currentThread().name == "link-session") step("pin")
                        return pin
                    }
                },
            identityPresent = {
                step("key?")
                hasKey
            },
        ).apply { pins.put(HandOffKeys.phone.spkiHash()) }

    val handOff: WatchHandOff =
        WatchHandOff(
            link = {
                // A hook and no step: nothing is taken by it.
                at["link"]?.invoke()
                if (Thread.currentThread().name != "link-hand-off") faults += "the link asked for on another thread"
                noted("the link")
                link
            },
            loadIdentity = {
                step("load")
                HandOffKeys.watch
            },
            requestWifi = { limitMs, onLost ->
                net.take()
                FakeRequest(limitMs, onLost).also { requests += it }
            },
            wakeLock = lockOf(wake),
            multicastLock = lockOf(multicast),
            addresses =
                object : AddressStore {
                    override fun get() = step("get").let { address }

                    override fun put(address: InetSocketAddress) {
                        step("put")
                        this@HandOffRig.address = address
                        stored += address
                    }

                    override fun clear() {
                        step("clear")
                        this@HandOffRig.address = null
                    }
                },
            recording = {
                step("recording?")
                isRecording
            },
            clock = clock,
            log = {
                noted("log")
                if (it in END_LINES && holds.any { hold -> hold.isHeld }) faults += "the end told before it"
                logged += it
                onLog()
            },
            config = config,
            newSession = { raw, identity, pins, routes, outbox, clock, config, events ->
                step("session")
                val stream =
                    object : ByteStream by raw {
                        override fun write(bytes: ByteArray) {
                            at["write"]?.invoke()
                            raw.write(bytes)
                        }
                    }
                val hooked =
                    object : LinkEvents by events {
                        override fun ready() {
                            step("before ready")
                            events.ready()
                            step("ready")
                        }

                        override fun closedWith(info: CloseInfo) {
                            at["closing"]?.invoke()
                            events.closedWith(info)
                            reasons += info
                            step("closed")
                        }
                    }
                Sessions.normalWatch(stream, identity, pins, routes, outbox, clock, config, hooked)
            },
            startDriver = {
                step("start")
                it.start()
            },
            startThread = { body ->
                step("thread")
                threads += thread(name = "link-hand-off", isDaemon = true) { body() }
            },
        )

    init {
        if (inFront) {
            isRecording = true
            handOff.appOpened()
            awaitIdle()
            isRecording = false
            steps.clear()
        }
    }

    fun gate() = Gate().also { gates += it }

    /** Holds the next arrival at [name] and only that. */
    fun holdAt(name: String): Gate {
        val gate = gate()
        at[name] = {
            at.remove(name)
            gate.hold()
        }
        return gate
    }

    fun walk(
        id: String,
        gpx: String = "<gpx/>",
    ) = link.outbox.add(gpx.toByteArray(), "1", newId = { id })

    /** Has [phone] stop in the middle of a walk, until the gate is opened. */
    fun stopHalfway(
        phone: TestPhone,
        id: String,
    ): Gate {
        val gate = gate()
        phone.stallAt(300_000, gate)
        address = phone.address
        walk(id, "g".repeat(LONG_WALK))
        handOff.walkSaved()
        gate.awaitArrival("the middle of the walk")
        return gate
    }

    /** Whether the walk still waits. */
    fun isQueued(id: String) = link.outbox.holds(id) && link.outbox.asideCount() == 0

    fun count(step: String) = steps.count { it == step }

    fun awaitStep(
        name: String,
        times: Int = 1,
    ) = eventually("$name, $times times") { count(name) >= times }

    /** Until no attempt runs and none follows. A trigger has started its thread when it returns. */
    fun awaitIdle() =
        threads.forEach {
            it.join(TimeUnit.SECONDS.toMillis(WAIT_S))
            assertFalse("an attempt still runs after $steps", it.isAlive)
        }

    /** What every way out must leave: a walk that is saved goes out. */
    fun assertServes(
        phone: TestPhone,
        id: String,
    ) {
        at.clear()
        hasWifi = true
        address = phone.address
        walk(id)
        handOff.walkSaved()
        eventually("the walk at the phone") { id in phone.stored }
        phone.hangUp()
        awaitIdle()
    }

    override fun close() {
        gates.forEach { it.open() }
        handOff.stop()
        awaitIdle()
        eventually("the end of every thread") { Thread.getAllStackTraces().keys.none { it.name.startsWith("link-") } }
        assertEquals("still held", 0, holds.count { it.isHeld })
        assertEquals("open sockets", 0, sockets.count { !it.isClosed })
        assertEquals("faults", emptyList<String>(), faults.toList())
        // Whatever else let the test pass, a hook that ran out of its time was not held as long as the test says.
        assertEquals("hooks that were let go by the time limit", 0, logged.count { "AssertionError" in it })
        assertNull("an attempt is said to look for the phone", handOff.look.value)
        val fixed = END_LINES + "link session: ended with something unsent"
        val classes = logged.filterNot { it in fixed }
        val classOnly = Regex("(hand-off|link (session|reader|writer)): [A-Z][A-Za-z]+")
        assertEquals("log lines that say more than they may", 0, classes.count { !classOnly.matches(it) })
        // Only an attempt of a paired watch loads the key. Of a class nobody can tell here whether it was the end.
        val attempts = count("load")
        val ended = logged.count { it in END_LINES }
        val mayBeLess = classes.any { it.startsWith("hand-off") }
        assertTrue("$ended end lines for $attempts attempts", ended == attempts || (mayBeLess && ended < attempts))
    }
}

/** A phone, and a rig for the test or for each of its cases. */
internal class HandOffRule : ExternalResource() {
    private val tmp = TemporaryFolder()
    lateinit var phone: TestPhone
        private set
    lateinit var rig: HandOffRig
        private set

    override fun before() {
        tmp.create()
        phone = TestPhone()
        rig = newRig()
    }

    private fun newRig(inFront: Boolean = true) = HandOffRig(tmp.newFolder(), inFront = inFront)

    /** Instead of the one there is, whose [HandOffRig.close] has its say first. */
    fun renew(inFront: Boolean = true) {
        rig.close()
        phone.stored.clear()
        rig = newRig(inFront)
    }

    fun <T> forEach(
        cases: Iterable<T>,
        test: (T) -> Unit,
    ) = cases.forEach {
        try {
            renew()
            test(it)
        } catch (e: Throwable) {
            throw AssertionError("$it: ${e.message}", e)
        }
    }

    override fun after() {
        try {
            rig.close()
        } finally {
            phone.close()
            tmp.delete()
        }
    }
}

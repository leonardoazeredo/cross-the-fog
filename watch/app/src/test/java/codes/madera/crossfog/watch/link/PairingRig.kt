package codes.madera.crossfog.watch.link

import codes.madera.crossfog.link.ByteStream
import codes.madera.crossfog.link.Clock
import codes.madera.crossfog.link.CloseInfo
import codes.madera.crossfog.link.CloseReason
import codes.madera.crossfog.link.Identity
import codes.madera.crossfog.link.LinkConfig
import codes.madera.crossfog.link.LinkEvents
import codes.madera.crossfog.link.PinStore
import codes.madera.crossfog.link.PinningTrustManager
import codes.madera.crossfog.link.QrPayload
import codes.madera.crossfog.link.SessionDriver
import codes.madera.crossfog.link.Sessions
import codes.madera.crossfog.link.Tls
import codes.madera.crossfog.link.TlsEnd
import codes.madera.crossfog.link.TlsListener
import codes.madera.crossfog.link.TlsSession
import codes.madera.crossfog.link.spkiHash
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import java.io.File
import java.io.IOException
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

private const val WAIT_S = 20L

/** Longer than the code's window, so that a test which moves the clock past that ends no connection by it. */
internal val ENDLESS = 3_600_000L.let { LinkConfig(it, it, it, silenceTimeoutMs = it, closeTimeoutMs = it) }

/** What a stranger gets in the tests in which one runs out of its time ([PairingRig.runOut]). */
internal const val RUNS_OUT_MS = 50L

/** The pin of one end, in memory. */
internal class MemoryPins(
    @Volatile var pin: ByteArray? = null,
) : PinStore {
    override fun get() = pin

    override fun put(pin: ByteArray) {
        this.pin = pin
    }

    override fun clear() {
        pin = null
    }

    override fun clearIfStale(keyIsGone: () -> Boolean) = error("not here")
}

/** The code's text read back, as the phone's scanner would. */
internal fun PairingCode.scanned() = checkNotNull(QrPayload.parse(text)) { "not a pairing code" }

internal fun QrPayload.address(): InetSocketAddress {
    val (host, port) = hint.removePrefix("tcp:").split(':')
    check(host == LOOPBACK.hostAddress) { "not the address the watch was given" }
    return InetSocketAddress(LOOPBACK, port.toInt())
}

/** The same watch at the same place, with a code that is not its own. */
internal fun QrPayload.withCode(code: ByteArray = ByteArray(16) { 7 }) = QrPayload(watchHash, code, hint)

/**
 * A phone's end of one pairing, for real, begun by its making. [beforeWrite] hears the number of each write after the
 * hello was answered: 1 and 2 are the proof's, 3 and 4 the confirmation's.
 */
internal class PairingPhone(
    qr: QrPayload,
    identity: Identity = HandOffKeys.phone,
    private val beforeWrite: (Int) -> Unit = {},
) : LinkEvents {
    val pins = MemoryPins()

    @Volatile var reason: CloseReason? = null

    @Volatile private var ready = false
    private val writes = AtomicInteger()
    private val ended = CountDownLatch(1)
    val socket = LoopbackSocket().apply { connect(qr.address(), 0) }

    init {
        SessionDriver(
            socket.getInputStream(),
            socket.getOutputStream(),
            socket::shutdownOutput,
            socket::close,
            RealClock,
            PATIENT,
            {},
            ended::countDown,
        ) { raw ->
            val hooked =
                object : ByteStream by raw {
                    override fun write(bytes: ByteArray) {
                        if (ready) beforeWrite(writes.incrementAndGet())
                        raw.write(bytes)
                    }
                }
            Sessions.pairingPhone(hooked, identity, qr, pins, RealClock, PATIENT, this)
        }.start()
    }

    override fun ready() {
        ready = true
    }

    override fun closed(
        reason: CloseReason,
        itemId: String?,
    ) = Unit

    override fun closedWith(info: CloseInfo) {
        reason = info.reason
    }

    /** As when the phone goes out of reach. */
    fun cut() = socket.close()

    fun awaitEnd(): CloseReason? {
        ended.within("the end of the phone's session")
        return reason
    }

    fun assertPairs() {
        assertEquals(CloseReason.PAIRING_COMPLETE, awaitEnd())
        assertTrue("the phone holds another key", HandOffKeys.watch.spkiHash().contentEquals(pins.get()))
    }

    fun assertIsRefused() {
        assertEquals(CloseReason.PAIRING_REFUSED, awaitEnd())
        assertTrue("the phone holds a key", pins.get() == null)
    }
}

/** A host that completes the handshake with a key of its own and then says nothing. */
internal class TlsOnlyHost(
    address: InetSocketAddress,
) : AutoCloseable {
    private val socket = LoopbackSocket().apply { connect(address, 0) }
    private val secure = CountDownLatch(1)
    private val raw =
        object : ByteStream {
            override fun write(bytes: ByteArray) = socket.getOutputStream().write(bytes)

            override fun close() = Unit
        }
    private val listener =
        object : TlsListener {
            override fun onSecure() = secure.countDown()

            override fun onPlain(
                bytes: ByteArray,
                offset: Int,
                length: Int,
            ) = Unit

            override fun onEnd(end: TlsEnd) = Unit
        }
    private val reader =
        thread(name = "tls-only-host", isDaemon = true) {
            val trust = PinningTrustManager.acceptingAnyKey()
            val engine = Tls.engine(HandOffKeys.other, trust, client = true)
            val tls = TlsSession(raw, engine, trust, RealClock, PATIENT, listener)
            // Cut off by the watch, which is what the test waits for.
            runCatching {
                tls.open()
                val bytes = ByteArray(4_096)
                while (true) {
                    val n = socket.getInputStream().read(bytes)
                    if (n < 0) break
                    tls.onBytes(bytes, 0, n)
                }
            }
        }

    fun awaitSecure() = secure.within("the handshake")

    fun awaitCut() {
        reader.join(TimeUnit.SECONDS.toMillis(WAIT_S))
        assertFalse("the watch did not hang up", reader.isAlive)
    }

    override fun close() = socket.close()
}

/**
 * A [WatchPairing] over a real [FilePinStore] and real sockets on 127.0.0.1, with fake parts. Every call it makes is a
 * named step, at which a test can do something: `at["load"] = { ... }`. [close] leaves it, so every test is also one
 * of leaving in the state it ends in, and checks what holds after every one: Wi-Fi was given back once for each
 * request and after every socket was closed, no thread is left, nothing was called under the lock, no log line says
 * more than a class or a fixed word, and nothing was shown after the leave.
 */
internal class PairingRig(
    dir: File,
    val clock: Clock = ManualClock(),
    private val config: LinkConfig = ENDLESS,
    private val acceptMs: Int = 20,
    keys: LinkIdentity? = null,
    joined: ((phoneReplaced: () -> Unit) -> WatchPairing) -> WatchPairing = { build -> build {} },
) : AutoCloseable {
    val steps = CopyOnWriteArrayList<String>()
    val at = ConcurrentHashMap<String, () -> Unit>()
    val logged = CopyOnWriteArrayList<String>()

    /** Without the driver's, whose threads may also say that a socket was closed under them. */
    val pairingLines get() = logged.filter { it.startsWith("pairing") }

    /** Every state, in order. */
    val states = CopyOnWriteArrayList<PairingState>()
    val requests = CopyOnWriteArrayList<FakeWifi>()
    val servers = CopyOnWriteArrayList<HookedServer>()
    val reasons = CopyOnWriteArrayList<CloseReason>()

    @Volatile var hasKey = true

    @Volatile var hasWifi = true

    /** Hears each state on the thread that shows it, before that goes on. */
    @Volatile var onState: (PairingState) -> Unit = {}

    val linkDir = File(dir, "link")

    /** What is stored, read past the steps. */
    val stored = FilePinStore(linkDir, {})
    private val begun = AtomicInteger()
    private val faults = CopyOnWriteArrayList<String>()
    private val threads = CopyOnWriteArrayList<Thread>()
    private val gates = CopyOnWriteArrayList<Gate>()
    private val phones = CopyOnWriteArrayList<PairingPhone>()
    private val scope = CoroutineScope(Job() + Dispatchers.Unconfined)

    fun step(name: String) {
        noted(name)
        steps += name
        at[name]?.invoke()
    }

    private fun noted(what: String) {
        if (pairing.lock.isHeldByCurrentThread) faults += "$what under the lock"
    }

    inner class FakeWifi(
        val onLost: () -> Unit,
    ) : PairingWifi {
        val cancelled = CountDownLatch(1)
        val released = AtomicInteger()

        override fun await(): Inet4Address? {
            step("await")
            return if (hasWifi) LOOPBACK as Inet4Address else null
        }

        override fun cancel() {
            noted("cancel")
            cancelled.countDown()
            at["cancel"]?.invoke()
        }

        override fun release() {
            if (servers.any { !it.isClosed || it.accepted.any { socket -> !socket.isClosed } }) {
                faults += "Wi-Fi given back with a socket open"
            }
            released.incrementAndGet()
            step("release")
        }
    }

    inner class HookedServer : ServerSocket(0, 4, LOOPBACK) {
        val accepted = CopyOnWriteArrayList<Socket>()
        val looks = AtomicInteger()

        override fun accept(): Socket {
            // A step for the first only: it waits again every few milliseconds.
            if (looks.getAndIncrement() == 0) step("accept")
            val socket =
                object : Socket() {
                    override fun close() {
                        noted("close")
                        super.close()
                        at["socket closed"]?.invoke()
                    }
                }
            implAccept(socket)
            accepted += socket
            step("accepted")
            return socket
        }

        override fun close() {
            noted("close")
            super.close()
            at["server closed"]?.invoke()
        }
    }

    private val hookedPins =
        object : PinStore by stored {
            override fun get(): ByteArray? {
                step("get")
                return stored.get()
            }

            override fun put(pin: ByteArray) {
                step("store")
                stored.put(pin)
                step("stored")
            }

            override fun clearIfStale(keyIsGone: () -> Boolean): Boolean {
                step("clear")
                return stored.clearIfStale(keyIsGone)
            }

            override fun clear() {
                step("remove")
                stored.clear()
                step("removed")
            }
        }

    private val keys = keys ?: HandOffKeys.watch.let { key -> LinkIdentity({ hasKey }, { key }, { key }, { key }) }

    val pairing: WatchPairing = joined(::build)

    private fun build(phoneReplaced: () -> Unit): WatchPairing =
        WatchPairing(
            pins = {
                begun.incrementAndGet()
                step("pins")
                hookedPins
            },
            identity =
                LinkIdentity(
                    isPresent = {
                        step("key?")
                        this.keys.isPresent()
                    },
                    load = {
                        step("load")
                        this.keys.load()
                    },
                    make = {
                        step("make")
                        this.keys.make().also { hasKey = true }
                    },
                    replace = {
                        step("replace")
                        this.keys.replace().also { hasKey = true }
                    },
                ),
            requestWifi = { limit, onLost ->
                assertEquals(90_000, limit)
                step("wifi")
                FakeWifi(onLost).also { requests += it }
            },
            phoneReplaced = {
                step("replaced")
                phoneReplaced()
            },
            clock = clock,
            log = {
                noted("log")
                logged += it
                at["log"]?.invoke()
            },
            config = config,
            acceptMs = acceptMs,
            listen = {
                step("listen")
                HookedServer().also { servers += it }
            },
            newSession = { raw, identity, offer, pins, clock, config, events ->
                step("session")
                val stream =
                    object : ByteStream by raw {
                        override fun write(bytes: ByteArray) {
                            at["write"]?.invoke()
                            raw.write(bytes)
                        }
                    }
                val hookedPut =
                    object : PinStore by pins {
                        override fun put(pin: ByteArray) {
                            step("put")
                            pins.put(pin)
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
                            step("before closed")
                            events.closedWith(info)
                            reasons += info.reason
                            step("closed")
                        }
                    }
                Sessions.pairingWatch(stream, identity, offer, hookedPut, clock, config, hooked)
            },
            startDriver = {
                step("start")
                it.start()
            },
            startThread = { body ->
                step("thread")
                threads += thread(name = "link-pairing", isDaemon = true) { body() }
            },
        )

    init {
        scope.launch {
            pairing.state.collect {
                states += it
                onState(it)
            }
        }
        scope.launch {
            pairing.attemptsOver.collect {
                if (requests.any { it.released.get() == 0 }) faults += "an attempt counted as over with Wi-Fi held"
            }
        }
    }

    /** The last one recorded: the flow itself shows a new one a moment before [states] has it. */
    val state: PairingState get() = states.last()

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

    fun count(step: String) = steps.count { it == step }

    fun awaitStep(name: String) = eventually(name) { count(name) > 0 }

    fun awaitState(what: PairingState) = eventually("$what") { state == what }

    /** Until a code is shown, with [notice]. */
    fun awaitCode(notice: PairingNotice? = null): PairingCode {
        var shown: PairingState.Showing? = null
        eventually("a code with the notice $notice") {
            shown = state as? PairingState.Showing
            shown != null && shown?.notice == notice
        }
        return shown!!.code
    }

    fun openToCode(): PairingCode {
        pairing.open()
        return awaitCode()
    }

    /** Dials with [qr]. */
    fun phone(
        qr: QrPayload,
        identity: Identity = HandOffKeys.phone,
        beforeWrite: (Int) -> Unit = {},
    ) = PairingPhone(qr, identity, beforeWrite).also { phones += it }

    /** A phone that stops before its write [at] until the gate opens. */
    fun phoneHeldAt(
        at: Int,
        qr: QrPayload,
    ): Pair<PairingPhone, Gate> {
        val gate = gate()
        val phone = phone(qr) { if (it == at) gate.hold() }
        gate.awaitArrival("the phone's write $at")
        return phone to gate
    }

    fun moveClock(ms: Long) = (clock as ManualClock).move(ms)

    /**
     * Moves the clock until the [nth] connection has run out of its time, which must be [RUNS_OUT_MS]: its driver looks
     * at the clock that often. The session is held there until the last move is over, so none reaches the one behind.
     */
    fun runOut(nth: Int = 1) {
        val gate = gate()
        at["before closed"] = { if (count("before closed") == nth) gate.hold() }
        eventually("the timeout of connection $nth") {
            (count("before closed") >= nth).also { if (!it) moveClock(RUNS_OUT_MS) }
        }
        at.remove("before closed")
        gate.open()
    }

    /** On a thread of its own: one that waits for whatever is held fails the test instead of hanging it. */
    fun leaveAtOnce() {
        val returned = CountDownLatch(1)
        thread {
            pairing.leave()
            returned.countDown()
        }
        returned.within("the return of the leave")
        assertEquals(PairingState.Idle, state)
    }

    /** Until no attempt runs and none follows. */
    fun awaitIdle() =
        threads.forEach {
            it.join(TimeUnit.SECONDS.toMillis(WAIT_S))
            assertFalse("an attempt still runs after $steps", it.isAlive)
        }

    /** What every way out must leave: a phone pairs. */
    fun assertPairsAgain() {
        at.clear()
        hasWifi = true
        pairing.leave()
        phone(openToCode().scanned()).assertPairs()
        awaitState(PairingState.Paired)
        assertStored(HandOffKeys.phone)
    }

    fun assertStored(phone: Identity?) {
        assertTrue("the stored pin is not as expected", stored.get().contentEquals(phone?.spkiHash()))
    }

    override fun close() {
        gates.forEach { it.open() }
        at.clear()
        pairing.leave()
        phones.forEach { it.cut() }
        awaitIdle()
        eventually("the end of every thread") { Thread.getAllStackTraces().keys.none { it.name.startsWith("link-") } }
        scope.cancel()
        assertEquals("shown after the leave", PairingState.Idle, states.last())
        assertEquals("attempts that are over", begun.get(), pairing.attemptsOver.value)
        assertEquals("requests not given back once", 0, requests.count { it.released.get() != 1 })
        assertEquals("open server sockets", 0, servers.count { !it.isClosed })
        assertEquals("open sockets", 0, servers.sumOf { server -> server.accepted.count { !it.isClosed } })
        assertEquals("faults", emptyList<String>(), faults.toList())
        // Whatever else let the test pass, a hook that ran out of its time was not held as long as the test says.
        assertEquals("hooks that were let go by the time limit", 0, logged.count { "AssertionError" in it })
        val classOnly = Regex("(pairing( key not usable)?|link (session|reader|writer)): [A-Z][A-Za-z]+")
        val ends = "ended: [A-Za-z]+(\\(again=[a-z]+\\))?"
        val fixed = Regex("pairing ($ends|(never ready|ready, then): [A-Z_]+|$CLEARED)|$UNSENT")
        assertEquals("log lines that say more", 0, logged.count { !classOnly.matches(it) && !fixed.matches(it) })
        assertFalse("a state that prints its code", states.any { "crossfog" in it.toString() })
    }
}

private const val CLEARED = "cleared: its key is gone"
private const val UNSENT = "link session: ended with something unsent"

internal fun busy(): Nothing = throw IOException("busy")

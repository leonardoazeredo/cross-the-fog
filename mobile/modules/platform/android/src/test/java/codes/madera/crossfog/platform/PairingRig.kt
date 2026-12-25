package codes.madera.crossfog.platform

import codes.madera.crossfog.link.ActivityOffer
import codes.madera.crossfog.link.ActivitySink
import codes.madera.crossfog.link.Clock
import codes.madera.crossfog.link.CloseInfo
import codes.madera.crossfog.link.CloseReason
import codes.madera.crossfog.link.Identity
import codes.madera.crossfog.link.LinkConfig
import codes.madera.crossfog.link.LinkEvents
import codes.madera.crossfog.link.PairingOffer
import codes.madera.crossfog.link.PhoneRouteStore
import codes.madera.crossfog.link.PinStore
import codes.madera.crossfog.link.QrPayload
import codes.madera.crossfog.link.RouteOffer
import codes.madera.crossfog.link.SessionDriver
import codes.madera.crossfog.link.Sessions
import codes.madera.crossfog.link.spkiHash
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketAddress
import java.nio.file.Files
import java.security.KeyStore
import java.security.PrivateKey
import java.security.cert.X509Certificate
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.concurrent.withLock
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue

/** The bound on every wait: far over what any test needs on a loaded machine, and under [PATIENT]'s limits. */
internal const val WAIT_S = 20L

/** Limits no test reaches unless it sets its own. */
internal val PATIENT = PairingLimits(60_000, LinkConfig(60_000, 60_000, 60_000, silenceTimeoutMs = 60_000, closeTimeoutMs = 60_000))

internal fun CountDownLatch.within(what: String) = assertTrue("$what did not happen in $WAIT_S s", await(WAIT_S, TimeUnit.SECONDS))

internal fun eventually(what: String, condition: () -> Boolean) {
  val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_S)
  while (!condition()) {
    if (System.nanoTime() > until) throw AssertionError("$what did not happen in $WAIT_S s")
    Thread.sleep(2)
  }
}

/** P-256 identities made by the JDK's `keytool` at test time, so no key is committed. Each is made once per run. */
internal object PairingKeys {
  private const val PASS = "changeit"
  private val dir = Files.createTempDirectory("pairing-keys").toFile().also { d ->
    Runtime.getRuntime().addShutdownHook(Thread { d.deleteRecursively() })
  }

  val phone by lazy { make("phone") }
  val watch by lazy { make("watch") }
  val other by lazy { make("other") }

  private fun make(name: String): Identity {
    val store = File(dir, "$name.p12")
    val process = ProcessBuilder(
      File(System.getProperty("java.home"), "bin/keytool").path, "-genkeypair", "-alias", name, "-dname", "CN=$name",
      "-keyalg", "EC", "-keysize", "256", "-validity", "36500",
      "-keystore", store.path, "-storetype", "PKCS12", "-storepass", PASS, "-keypass", PASS,
    ).redirectErrorStream(true).start()
    process.inputStream.readBytes()
    check(process.waitFor(60, TimeUnit.SECONDS) && process.exitValue() == 0) { "keytool failed" }
    val keys = KeyStore.getInstance("PKCS12").apply { store.inputStream().use { load(it, PASS.toCharArray()) } }
    return object : Identity {
      override val chain = keys.getCertificateChain(name).map { it as X509Certificate }
      override val key = keys.getKey(name, PASS.toCharArray()) as PrivateKey
    }
  }
}

/** For a link that never pairs. */
internal fun noIdentity(isPresent: () -> Boolean = { true }) = LinkIdentity(isPresent, load = { error("not here") }, make = { error("not here") }, replace = { error("not here") })

internal class TestClock : Clock {
  @Volatile var ahead = 0L

  override fun nowMillis() = System.nanoTime() / 1_000_000 + ahead
}

/** The only client socket of these tests. Whatever broken code makes of an address, no test may reach out of this machine. */
internal open class LoopbackSocket : Socket() {
  override fun connect(endpoint: SocketAddress, timeout: Int) {
    if (!(endpoint as InetSocketAddress).address.isLoopbackAddress) throw IOException("not a loopback address")
    super.connect(endpoint, timeout)
  }
}

/** A log line may hold a role and a class name, or be the driver's one fixed line of [fixed]. */
internal fun assertClassesOnly(role: String, logged: List<String>, fixed: List<String> = emptyList()) {
  val classOnly = Regex("($role|link (session|reader|writer)): [A-Z][A-Za-z]+")
  assertEquals("log lines that say more than a class", emptyList<String>(), logged.filterNot { classOnly.matches(it) || it in fixed }.map { "a line" })
}

/** Listens on 127.0.0.1 and gives each connection to [serve], one after the other, until it is closed. */
internal class Listener(private val serve: (Socket) -> Unit) : AutoCloseable {
  private val server = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
  private val open = CopyOnWriteArrayList<Socket>()
  @Volatile private var closing = false
  val port = server.localPort
  private val acceptor = thread(name = "test-listener") {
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
    Socket(server.inetAddress, port).close()
    acceptor.join(TimeUnit.SECONDS.toMillis(WAIT_S))
    assertFalse("the listener still runs", acceptor.isAlive)
    open.forEach { it.close() }
    server.close()
  }

  companion object {
    fun qr(watchHash: ByteArray, code: ByteArray, port: Int) = QrPayload(watchHash, code, "tcp:127.0.0.1:$port").encode()
  }
}

/** The watch's end of a pairing, for real: its session under a driver. */
internal class PairingWatch(private val identity: Identity = PairingKeys.watch) : AutoCloseable {
  val clock = TestClock()
  val offer = PairingOffer(clock, PATIENT.session)
  @Volatile var pin: ByteArray? = null

  /** Runs on the watch's session thread before it stores the phone's key, and so before it says done. */
  @Volatile var beforeStore: () -> Unit = {}

  /** Once all is said, before this end of the connection is closed. */
  @Volatile var beforeEnd: () -> Unit = {}
  private val pins = object : PinStore {
    override fun get() = pin

    override fun put(pin: ByteArray) {
      beforeStore()
      this@PairingWatch.pin = pin.copyOf()
    }

    override fun clear() = error("the watch clears nothing here")

    override fun clearIfStale(keyIsGone: () -> Boolean) = error("the watch clears nothing here")
  }
  private val listener = Listener { socket ->
    val ended = CountDownLatch(1)
    SessionDriver(
      socket.getInputStream(), socket.getOutputStream(), { beforeEnd().also { socket.shutdownOutput() } }, socket::close,
      clock, PATIENT.session, {}, ended::countDown,
    ) { raw -> Sessions.pairingWatch(raw, identity, offer, pins, clock, PATIENT.session, Quiet) }.start()
    ended.await(WAIT_S, TimeUnit.SECONDS)
  }
  val port = listener.port

  /** The code this watch shows; made once, as the offer forgets it when it is used. */
  val qr: String = offer.payload(identity.spkiHash(), "tcp:127.0.0.1:$port").encode()

  override fun close() = listener.close()

  object Quiet : LinkEvents {
    override fun ready() = Unit

    override fun closed(reason: CloseReason, itemId: String?) = Unit
  }
}

/**
 * The phone's end: a [PhonePairing] and a [LinkState] over one [FilePinStore], joined as [PhoneLink] joins them, with a
 * hook at each step. [close] checks what holds after every test: the slot is free, no socket is open, no thread is
 * left, nothing ran under the lock that must not, and no log line holds more than a class name.
 */
internal class PhoneEnd(val dir: File, private val limits: PairingLimits = PATIENT) : AutoCloseable {
  val events = CopyOnWriteArrayList<Boolean>()
  val logged = CopyOnWriteArrayList<String>()
  val steps = CopyOnWriteArrayList<String>()
  val sockets = CopyOnWriteArrayList<HookedSocket>()

  /** Each address asked for, with the limit the connect was given. */
  val connects = CopyOnWriteArrayList<Pair<SocketAddress, Int>>()
  val drivers = CopyOnWriteArrayList<SessionDriver>()
  val clock = TestClock()

  /** Why each session closed: an attempt that was cancelled reports the same whatever its session did. */
  val reasons = CopyOnWriteArrayList<CloseReason>()
  private val calls = CopyOnWriteArrayList<Call>()
  private val underLock = CopyOnWriteArrayList<String>()

  @Volatile var hasKey = true
  @Volatile var onAskKey: () -> Unit = {}

  /** As the key is loaded or made. */
  @Volatile var onKey: () -> Unit = {}

  /** Before [onKey], as the key is loaded: one that is there and cannot be used. */
  @Volatile var onLoad: () -> Unit = {}
  @Volatile var onEmit: (Boolean) -> Unit = {}
  @Volatile var onConnect: (connect: () -> Unit) -> Unit = { it() }
  @Volatile var onCloseSocket: () -> Unit = {}
  @Volatile var onStreams: () -> Unit = {}
  @Volatile var onStart: (start: () -> Unit) -> Unit = { it() }
  @Volatile var onPut: (put: () -> Unit) -> Unit = { it() }
  @Volatile var onClear: (clear: () -> Unit) -> Unit = { it() }

  /** On the session's thread, before the attempt hears how the session ended. */
  @Volatile var onSessionEnd: () -> Unit = {}
  @Volatile var onSync: () -> Unit = {}
  @Volatile var newSession: NewPairingSession = Sessions::pairingPhone

  private val file = FilePinStore(File(dir, "link")) { onSync() }

  val pins = object : PinStore by file {
    override fun put(pin: ByteArray) = onPut { file.put(pin) }

    override fun clear() = onClear { file.clear() }

    override fun clearIfStale(keyIsGone: () -> Boolean): Boolean = synchronized(file) {
      keyIsGone().also { if (it) clear() }
    }
  }

  inner class HookedSocket : LoopbackSocket() {
    override fun connect(endpoint: SocketAddress, timeout: Int) {
      notUnderLock("connect")
      steps += "connect"
      connects += endpoint to timeout
      onConnect { super.connect(endpoint, timeout) }
    }

    override fun getInputStream() = onStreams().let { super.getInputStream() }

    override fun close() {
      notUnderLock("close")
      onCloseSocket()
      super.close()
    }
  }

  private val identity = LinkIdentity(
    isPresent = {
      notUnderLock("isPresent")
      onAskKey()
      hasKey
    },
    load = { key("load", onLoad) },
    make = { key("make").also { hasKey = true } },
    replace = { key("replace").also { hasKey = true } },
  )

  private fun key(how: String, first: () -> Unit = {}): Identity {
    notUnderLock(how)
    steps += how
    first()
    onKey()
    return PairingKeys.phone
  }

  val pairing: PhonePairing = PhonePairing(
    pins,
    identity,
    announce = { state.announce() },
    log = { logged += it },
    limits = limits,
    clock = clock,
    newSocket = { HookedSocket().also { sockets += it } },
    newSession = { raw, identity, qr, pins, clock, config, events ->
      newSession(raw, identity, qr, pins, clock, config, object : LinkEvents by events {
        override fun closedWith(info: CloseInfo) {
          reasons += info.reason
          onSessionEnd()
          events.closedWith(info)
        }
      })
    },
    startDriver = { driver ->
      drivers += driver
      onStart { driver.start() }
    },
  )

  val state: LinkState = LinkState(
    pins,
    identity.isPresent,
    onChange = {
      notUnderLock("emit")
      assertFalse("reachable", it.reachable)
      steps += "emit ${it.paired}"
      events += it.paired
      onEmit(it.paired)
    },
    clearPin = pairing::unpair,
  )

  private fun notUnderLock(what: String) {
    if (pairing.lock.isHeldByCurrentThread) underLock += what
  }

  /** One call of `pair`, on a thread of its own. */
  inner class Call internal constructor(qr: String) {
    private val outcomes = CopyOnWriteArrayList<PairFailureKind?>()
    private val reported = CountDownLatch(1)
    val thread = thread(name = "test-pair") {
      pairing.pair(qr) {
        notUnderLock("report")
        steps += "report"
        outcomes += it
        reported.countDown()
      }
    }

    val isOver get() = reported.count == 0L

    fun outcome(): PairFailureKind? {
      reported.within("the outcome")
      return outcomes.first()
    }

    fun assertReportedOnce() {
      thread.join(TimeUnit.SECONDS.toMillis(WAIT_S))
      assertFalse("a call still runs", thread.isAlive)
      assertEquals("reports of one call", 1, outcomes.size)
    }
  }

  fun call(qr: String) = Call(qr).also { calls += it }

  fun outcomeOf(qr: String) = call(qr).outcome()

  /** Waits until another thread wants the lock this thread holds. */
  fun awaitQueued() = eventually("a thread at the lock") { pairing.lock.hasQueuedThreads() }

  /** Runs [act] as the one event that comes before the store of the pin: holds the lock, lets the watch say done, and waits for the session to want the lock. */
  fun justBeforeTheStore(watchMayStore: CountDownLatch, act: () -> Unit) = pairing.lock.withLock {
    watchMayStore.countDown()
    awaitQueued()
    act()
  }

  /** What every way out must leave: another call pairs. */
  fun pairsAgain() {
    onKey = {}
    onLoad = {}
    onAskKey = {}
    onEmit = {}
    onConnect = { it() }
    onCloseSocket = {}
    onStreams = {}
    onStart = { it() }
    onPut = { it() }
    onClear = { it() }
    onSync = {}
    onSessionEnd = {}
    newSession = Sessions::pairingPhone
    PairingWatch(PairingKeys.other).use { watch ->
      assertEquals("another pairing", null, outcomeOf(watch.qr))
      assertTrue("the other watch's pin", PairingKeys.other.spkiHash().contentEquals(pins.get()))
      assertEquals("the last status", true, events.last())
    }
  }

  override fun close() {
    noLinkThreads()
    calls.forEach { it.assertReportedOnce() }
    assertEquals("ran under the lock", emptyList<String>(), underLock.toList())
    assertEquals("open sockets", 0, sockets.count { !it.isClosed })
    assertClassesOnly("pairing( key not usable)?", logged)
  }

  companion object {
    fun noLinkThreads() = eventually("the end of every driver thread") {
      Thread.getAllStackTraces().keys.none { it.name.startsWith("link-") }
    }
  }
}

/** The stores of a normal session that must never come to carry anything, for a peer that only refuses. */
internal class PhoneLinkStandIn(private val pin: ByteArray) : PinStore, PhoneRouteStore, ActivitySink {
  override fun get() = pin.copyOf()

  override fun put(pin: ByteArray) = error("not here")

  override fun clear() = error("not here")

  override fun clearIfStale(keyIsGone: () -> Boolean) = error("not here")

  override fun nextQueued(): RouteOffer? = null

  override fun markDelivered(routeId: String, revision: String) = error("not here")

  override fun store(offer: ActivityOffer) = error("not here")
}

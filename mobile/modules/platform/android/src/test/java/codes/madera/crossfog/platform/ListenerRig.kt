package codes.madera.crossfog.platform

import codes.madera.crossfog.link.ActivityOffer
import codes.madera.crossfog.link.ActivityOutbox
import codes.madera.crossfog.link.ActivitySink
import codes.madera.crossfog.link.ByteStream
import codes.madera.crossfog.link.Clock
import codes.madera.crossfog.link.CloseInfo
import codes.madera.crossfog.link.CloseReason
import codes.madera.crossfog.link.Framing
import codes.madera.crossfog.link.Hello
import codes.madera.crossfog.link.Identity
import codes.madera.crossfog.link.ItemRefusedException
import codes.madera.crossfog.link.LinkConfig
import codes.madera.crossfog.link.LinkEvents
import codes.madera.crossfog.link.Message
import codes.madera.crossfog.link.Messages
import codes.madera.crossfog.link.PhoneRouteStore
import codes.madera.crossfog.link.PinStore
import codes.madera.crossfog.link.PinningTrustManager
import codes.madera.crossfog.link.Protocol
import codes.madera.crossfog.link.Refusal
import codes.madera.crossfog.link.RefusalReason
import codes.madera.crossfog.link.RouteOffer
import codes.madera.crossfog.link.SaveResult
import codes.madera.crossfog.link.SessionDriver
import codes.madera.crossfog.link.Sessions
import codes.madera.crossfog.link.Tls
import codes.madera.crossfog.link.TlsEnd
import codes.madera.crossfog.link.TlsListener
import codes.madera.crossfog.link.TlsSession
import codes.madera.crossfog.link.WatchRouteStore
import codes.madera.crossfog.link.spkiHash
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FilterInputStream
import java.io.FilterOutputStream
import java.io.IOException
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.crypto.spec.SecretKeySpec
import kotlin.concurrent.thread
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue

internal val LOOPBACK = InetAddress.getByName("127.0.0.1")

/**
 * Closed by the listener under its own accept, as in the app. The macOS kernel holds up such a close now and then, once in
 * ten thousand or more, and any connect frees it; [freeAStuckClose] is for that and does nothing else.
 */
internal open class LoopbackServer : ServerSocket(0, 50, LOOPBACK) {
  override fun close() {
    val port = localPort
    val closed = CountDownLatch(1)
    thread(name = "test-unstick", isDaemon = true) { freeAStuckClose(port, closed) }
    try {
      super.close()
    } finally {
      closed.countDown()
    }
  }

  private fun freeAStuckClose(port: Int, closed: CountDownLatch) {
    while (!closed.await(3, TimeUnit.SECONDS)) {
      println("a close of the server socket is stuck in the kernel")
      runCatching { LoopbackSocket().use { it.connect(InetSocketAddress(LOOPBACK, port), 1_000) } }
    }
  }
}

/**
 * Holds the next arrival at the step [at] sets; returns what says that it is there and what lets it go. That one is added
 * to this list, for the end of the test to open.
 */
internal fun MutableList<CountDownLatch>.holdNext(what: String, at: (() -> Unit) -> Unit): Pair<CountDownLatch, CountDownLatch> {
  val there = CountDownLatch(1)
  val go = CountDownLatch(1).also(::add)
  at {
    at {}
    there.countDown()
    go.within(what)
  }
  return there to go
}

/** Every line the listener may log about how a session closed. */
internal val CLOSED_LINES = CloseReason.entries.map { "listener: closed $it" }

/**
 * The phone's end: a [PhoneListener] over a real [PhoneLink], with a hook at each step. [close] stops it, so every test
 * is also one of a stop in the state it leaves, and checks what holds after every one: one end signal, no thread left, no
 * socket open, nothing called under the listener's lock, and no log line that says more than a class name.
 */
internal class ListenerEnd(
  private val dir: File,
  config: LinkConfig = PATIENT.session,
  clock: Clock = TestClock(),
  acceptPauseMs: Long = 1,
) : AutoCloseable {
  /** One session of the phone's, in the order they were made. */
  class Seen {
    val ready = CountDownLatch(1)
    val closed = CountDownLatch(1)
    @Volatile var info: CloseInfo? = null

    fun reason(): CloseReason {
      closed.within("the end of the phone's session")
      return info!!.reason
    }
  }

  val sessions = CopyOnWriteArrayList<Seen>()
  val emitted = CopyOnWriteArrayList<Pair<String, String?>>()
  val logged = CopyOnWriteArrayList<String>()
  val accepted = CopyOnWriteArrayList<HookedSocket>()

  /** How many drivers were to be started. */
  val starts = CopyOnWriteArrayList<SessionDriver>()

  /** What the ledger's file held after each write to its folder: a confirmation wipes a count, so the last text would not show one. */
  val ledgerTexts = CopyOnWriteArrayList<String>()
  private val underLock = CopyOnWriteArrayList<String>()
  private val ends = CopyOnWriteArrayList<Boolean>()

  /** Whether the end had come by then. */
  private val acceptEnds = CopyOnWriteArrayList<Boolean>()

  @Volatile var onAccept: () -> Unit = {}
  @Volatile var onLoad: () -> Unit = {}
  @Volatile var onStreams: () -> Unit = {}
  @Volatile var onStart: () -> Unit = {}
  @Volatile var onLog: () -> Unit = {}
  @Volatile var onEnd: () -> Unit = {}
  @Volatile var onAcceptEnd: () -> Unit = {}

  /** On the session's thread, before the listener hears that the session is ready. */
  @Volatile var beforeReady: () -> Unit = {}

  /** On the session's thread, after the handshake's look at the pin. */
  @Volatile var afterPin: () -> Unit = {}

  /** On the session's thread, before the listener is asked to store a walk. */
  @Volatile var beforeStore: () -> Unit = {}

  /** Inside the listener's look at the queue. */
  @Volatile var onNextQueued: () -> Unit = {}

  /** As the page is told, and so once a walk is stored. */
  @Volatile var onEmit: () -> Unit = {}

  /** Inside the event the listener passes on. */
  @Volatile var onReady: () -> Unit = {}
  @Volatile var onRefused: () -> Unit = {}

  /**
   * A write on a socket that is closed is lost without a word. A stop closes a stranger's socket, and a write that fails
   * on it ends the session at some moment; so it goes on to all that had arrived.
   */
  @Volatile var losesWrites = false
  @Volatile var acceptCalls = 0

  /** Whether the last look at the queue found it empty. */
  @Volatile var foundNoRoute = false

  inner class HookedSocket : LoopbackSocket() {
    override fun getInputStream() = notUnderLock("streams").let { onStreams() }.let { super.getInputStream() }

    override fun getOutputStream(): OutputStream = object : FilterOutputStream(super.getOutputStream()) {
      override fun write(b: ByteArray, off: Int, len: Int) {
        try {
          out.write(b, off, len)
        } catch (e: IOException) {
          if (!losesWrites) throw e
        }
      }
    }

    override fun shutdownOutput() {
      notUnderLock("shutdownOutput")
      super.shutdownOutput()
    }

    override fun close() {
      notUnderLock("close")
      super.close()
    }
  }

  private inner class HookedServer : LoopbackServer() {
    override fun accept(): Socket {
      notUnderLock("accept")
      acceptCalls++
      onAccept()
      val socket = HookedSocket()
      implAccept(socket)
      accepted += socket
      return socket
    }

    override fun close() {
      notUnderLock("close the server")
      super.close()
    }
  }

  val server: ServerSocket = HookedServer()
  private val key = SecretKeySpec(ByteArray(32) { 7 }, "AES")
  private val link = PhoneLink(
    staging = StagingStore(File(dir, "staging"), key, StoreKind.STAGING, {}),
    outbox = StagingStore(File(dir, "outbox"), key, StoreKind.OUTBOX, {}),
    linkDir = File(dir, "link"),
    syncDir = { File(it, StoredNames.LINK_LEDGER_FILE).takeIf(File::isFile)?.let { f -> ledgerTexts += f.readText() } },
    identity = noIdentity(),
    log = { logged += it },
    onPairing = {},
    onUnpair = {},
  ) { name, payload ->
    notUnderLock("emit")
    onEmit()
    emitted += name to (payload["routeId"] ?: payload["activityId"]) as String?
  }.apply { pins.put(PairingKeys.watch.spkiHash()) }

  val listener = PhoneListener(
    server,
    loadIdentity = {
      notUnderLock("load")
      onLoad()
      PairingKeys.phone
    },
    pins = object : PinStore by link.pins {
      override fun get() = notUnderLock("pin").let { link.pins.get() }.also { afterPin() }
    },
    routes = object : PhoneRouteStore {
      override fun nextQueued(): RouteOffer? {
        notUnderLock("nextQueued")
        return link.routes.nextQueued().also {
          foundNoRoute = it == null
          onNextQueued()
        }
      }

      override fun markDelivered(routeId: String, revision: String) =
        notUnderLock("markDelivered").let { link.routes.markDelivered(routeId, revision) }
    },
    sink = object : ActivitySink {
      override fun store(offer: ActivityOffer) = notUnderLock("store").let { link.sink.store(offer) }
    },
    events = object : LinkEvents by link.events {
      override fun ready() {
        notUnderLock("ready")
        onReady()
        link.events.ready()
      }

      override fun closedWith(info: CloseInfo) {
        notUnderLock("closedWith")
        link.events.closedWith(info)
      }

      override fun itemRefused(refusal: Refusal) {
        notUnderLock("itemRefused")
        onRefused()
        link.events.itemRefused(refusal)
      }
    },
    log = {
      notUnderLock("log")
      logged += it
      onLog()
    },
    onEnd = {
      notUnderLock("onEnd")
      ends += true
      onEnd()
    },
    config = config,
    clock = clock,
    acceptPauseMs = acceptPauseMs,
    newSession = { raw, identity, pins, routes, sink, clock, config, events ->
      val seen = Seen().also { sessions += it }
      val hooked = object : ActivitySink {
        override fun store(offer: ActivityOffer) = beforeStore().let { sink.store(offer) }
      }
      Sessions.normalPhone(raw, identity, pins, routes, hooked, clock, config, object : LinkEvents by events {
        override fun ready() {
          beforeReady()
          events.ready()
          seen.ready.countDown()
        }

        override fun closedWith(info: CloseInfo) {
          seen.info = info
          try {
            events.closedWith(info)
          } finally {
            // Last, so that a test that waits for it can look at what the ledger did.
            seen.closed.countDown()
          }
        }
      })
    },
    startDriver = {
      notUnderLock("start")
      starts += it
      onStart()
      it.start()
    },
    onAcceptEnd = {
      notUnderLock("onAcceptEnd")
      acceptEnds += ends.isNotEmpty()
      onAcceptEnd()
    },
  )

  private fun notUnderLock(what: String) {
    if (listener.lock.isHeldByCurrentThread) underLock += what
  }

  fun start() = also { listener.start() }

  fun queue(id: String, gpx: String = "<gpx/>") =
    link.routes.queue(id, """{"routeId":"$id","name":"Route","createdAt":"2026-11-16T10:00:00Z","gpx":"$gpx"}""".toByteArray())

  /** The walks that were stored and not only announced. */
  fun staged(): List<String> = File(dir, "staging").list().orEmpty().filter { it.endsWith(".bin") }.map { it.removeSuffix(".bin") }

  /** Whether the route waits in the queue's folder: delivered and set aside ones do not. */
  fun isQueued(id: String) = File(dir, "outbox/$id.bin").exists()

  fun connect() = LoopbackSocket().apply { connect(InetSocketAddress(LOOPBACK, server.localPort), 0) }

  fun awaitStarts(count: Int) = eventually("driver $count") { starts.size >= count }

  fun session(index: Int): Seen {
    eventually("session $index") { sessions.size > index }
    return sessions[index]
  }

  val readySessions get() = sessions.count { it.ready.count == 0L }

  fun event(name: String, id: String) = eventually("$name of an item") { (name to id) in emitted }

  /** Until the accept thread waits for a stranger's place, or in its pause. */
  fun awaitAcceptThreadIn(state: Thread.State) = eventually("the accept thread $state") {
    Thread.getAllStackTraces().keys.any { it.name == "link-listener" && it.state == state }
  }

  fun awaitEnd() = eventually("the listener's end") { ends.isNotEmpty() }

  val hasEnded get() = ends.isNotEmpty()

  override fun close() {
    listener.stop()
    awaitEnd()
    PhoneEnd.noLinkThreads()
    assertEquals("end signals", 1, ends.size)
    assertEquals("one signal of the last accept, before the end's", listOf(false), acceptEnds.toList())
    assertTrue("the server socket is open", server.isClosed)
    assertEquals("open sockets", 0, accepted.count { !it.isClosed })
    assertEquals("called under the lock", emptyList<String>(), underLock.toList())
    // Whatever else let the test pass, a hook that ran out of its time was not held as long as the test says.
    assertEquals("hooks that were let go by the time limit", 0, logged.count { "AssertionError" in it })
    val closed = sessions.mapNotNull { it.info }.map { "listener: closed ${it.reason}" }
    assertEquals("a line for each session that closed", closed.sorted(), logged.filter { it in CLOSED_LINES }.sorted())
    assertClassesOnly("listener", logged, CLOSED_LINES + "link session: ended with something unsent")
  }
}

/** What a watch keeps between its sessions. */
internal class WatchStores : WatchRouteStore, ActivityOutbox {
  val saved = CopyOnWriteArrayList<String>()
  val refused = CopyOnWriteArrayList<String>()
  val walks = CopyOnWriteArrayList<ActivityOffer>()

  override fun save(offer: RouteOffer): SaveResult {
    if (offer.routeId in refused) throw ItemRefusedException(RefusalReason.UNREADABLE)
    saved += offer.routeId
    return SaveResult.SAVED
  }

  override fun next(): ActivityOffer? = walks.firstOrNull()

  override fun delete(activityId: String) {
    walks.removeIf { it.activityId == activityId }
  }
}

/**
 * The watch's end of one connection, for real. After [vanishAt] bytes it reads nothing more, and after [stallAt] bytes it
 * sends nothing more, until [goOn]; its socket stays open.
 */
internal class WatchEnd(
  private val socket: Socket,
  stores: WatchStores = WatchStores(),
  identity: Identity = PairingKeys.watch,
  vanishAt: Long = Long.MAX_VALUE,
  stallAt: Long = Long.MAX_VALUE,
) : AutoCloseable {
  val vanished = CountDownLatch(1)
  private val ended = CountDownLatch(1)
  private val released = CountDownLatch(1)
  private val closed = CopyOnWriteArrayList<CloseReason>()
  private val input = object : FilterInputStream(socket.getInputStream()) {
    private var seen = 0L

    override fun read(b: ByteArray, off: Int, len: Int): Int {
      if (seen >= vanishAt) {
        vanished.countDown()
        released.await()
      }
      return super.read(b, off, len).also { seen += it }
    }
  }
  private val output = object : FilterOutputStream(socket.getOutputStream()) {
    private var sent = 0L

    override fun write(b: ByteArray, off: Int, len: Int) {
      if (sent >= stallAt) {
        vanished.countDown()
        released.await()
      }
      out.write(b, off, len)
      sent += len
    }
  }
  private val clock = TestClock()
  private val driver = SessionDriver(
    input, output, socket::shutdownOutput, socket::close, clock, PATIENT.session, {}, ended::countDown,
  ) { raw ->
    val pins = PhoneLinkStandIn(PairingKeys.phone.spkiHash())
    Sessions.normalWatch(raw, identity, pins, stores, stores, clock, PATIENT.session, object : LinkEvents {
      override fun ready() = Unit

      override fun closed(reason: CloseReason, itemId: String?) {
        closed += reason
      }
    })
  }.apply { start() }

  /** Ends the session from the watch's side. */
  fun hangUp() = driver.close()

  fun goOn() = released.countDown()

  fun reason(): CloseReason {
    ended.within("the end of the watch's driver")
    return closed.single()
  }

  /**
   * [reason], for a watch whose phone is gone. Its kernel may have told it nothing of that: on macOS a reset that meets a
   * write can get lost. Then it is the watch's own limit for silence that ends it, once it has read all that had arrived.
   */
  fun reasonWithThePhoneGone(): CloseReason {
    eventually("the watch to have read all") { runCatching { socket.getInputStream().available() == 0 }.getOrDefault(true) }
    eventually("the end of the watch's driver") {
      clock.ahead += PATIENT.session.silenceTimeoutMs
      driver.wake()
      ended.count == 0L
    }
    return closed.single()
  }

  override fun close() {
    // Before the read goes on, or a vanished watch would still take its route in.
    socket.close()
    released.countDown()
    ended.within("the end of the watch's driver")
  }
}

/**
 * A paired watch that sends the end of its handshake, its hello and [offers] in one piece, which the phone reads as one
 * chunk. The app's own waits for the phone's hello before it offers anything; the phone's rules must not rest on that.
 */
internal class HastyWatch(private val socket: Socket, private val offers: List<Message>) : AutoCloseable {
  private val out = ByteArrayOutputStream()
  private var secure = false
  private val trust = PinningTrustManager.expecting(PairingKeys.phone.spkiHash())
  private val raw = object : ByteStream {
    override fun write(bytes: ByteArray) = out.write(bytes)

    override fun close() = Unit
  }
  private val tls: TlsSession = TlsSession(
    raw, Tls.engine(PairingKeys.watch, trust, client = true), trust, TestClock(), PATIENT.session,
    object : TlsListener {
      override fun onSecure() {
        for (message in listOf(Hello(Protocol.SUPPORTED)) + offers) tls.write(Framing.encode(Messages.encode(message)))
        secure = true
      }

      override fun onPlain(bytes: ByteArray, offset: Int, length: Int) = Unit

      override fun onEnd(end: TlsEnd) = Unit
    },
  )

  /** Returns once everything is sent. */
  fun send() = apply {
    tls.open()
    flush()
    val chunk = ByteArray(16 * 1024)
    while (!secure) {
      val n = socket.getInputStream().read(chunk)
      check(n > 0) { "the phone hung up" }
      tls.onBytes(chunk, 0, n)
      flush()
    }
  }

  private fun flush() {
    socket.getOutputStream().write(out.toByteArray())
    out.reset()
  }

  override fun close() = socket.close()
}

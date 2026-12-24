package codes.madera.crossfog.platform

import codes.madera.crossfog.link.ActivityOffer
import codes.madera.crossfog.link.ActivityOutbox
import codes.madera.crossfog.link.ActivitySink
import codes.madera.crossfog.link.Clock
import codes.madera.crossfog.link.CloseInfo
import codes.madera.crossfog.link.CloseReason
import codes.madera.crossfog.link.Identity
import codes.madera.crossfog.link.ItemRefusedException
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
import codes.madera.crossfog.link.WatchRouteStore
import codes.madera.crossfog.link.spkiHash
import java.io.File
import java.io.FilterInputStream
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

private val LOOPBACK = InetAddress.getByName("127.0.0.1")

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

  @Volatile var onAccept: () -> Unit = {}
  @Volatile var onLoad: () -> Unit = {}
  @Volatile var onStreams: () -> Unit = {}
  @Volatile var onStart: () -> Unit = {}
  @Volatile var onLog: () -> Unit = {}
  @Volatile var onEnd: () -> Unit = {}

  /** On the session's thread, before the listener hears that the session is ready. */
  @Volatile var beforeReady: () -> Unit = {}

  /** Inside the event the listener passes on. */
  @Volatile var onReady: () -> Unit = {}
  @Volatile var onRefused: () -> Unit = {}
  @Volatile var acceptCalls = 0

  /** Whether the last look at the queue found it empty. */
  @Volatile var foundNoRoute = false

  inner class HookedSocket : LoopbackSocket() {
    override fun getInputStream() = notUnderLock("streams").let { onStreams() }.let { super.getInputStream() }

    override fun shutdownOutput() {
      notUnderLock("shutdownOutput")
      super.shutdownOutput()
    }

    override fun close() {
      notUnderLock("close")
      super.close()
    }
  }

  /**
   * Closed by the listener under its own accept, as in the app. The macOS kernel holds up such a close now and then, once in
   * ten thousand or more, and any connect frees it; [freeAStuckClose] is for that and does nothing else.
   */
  private inner class HookedServer : ServerSocket(0, 50, LOOPBACK) {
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

  val server: ServerSocket = HookedServer()
  private val key = SecretKeySpec(ByteArray(32) { 7 }, "AES")
  private val link = PhoneLink(
    staging = StagingStore(File(dir, "staging"), key, StoreKind.STAGING, {}),
    outbox = StagingStore(File(dir, "outbox"), key, StoreKind.OUTBOX, {}),
    linkDir = File(dir, "link"),
    syncDir = { File(it, StoredNames.LINK_LEDGER_FILE).takeIf(File::isFile)?.let { f -> ledgerTexts += f.readText() } },
    identity = noIdentity(),
    log = { logged += it },
  ) { name, payload ->
    notUnderLock("emit")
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
      override fun get() = notUnderLock("pin").let { link.pins.get() }
    },
    routes = object : PhoneRouteStore {
      override fun nextQueued() = notUnderLock("nextQueued").let { link.routes.nextQueued() }.also { foundNoRoute = it == null }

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
      Sessions.normalPhone(raw, identity, pins, routes, sink, clock, config, object : LinkEvents by events {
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
  )

  private fun notUnderLock(what: String) {
    if (listener.lock.isHeldByCurrentThread) underLock += what
  }

  fun start() = also { listener.start() }

  fun queue(id: String, gpx: String = "<gpx/>") =
    link.routes.queue(id, """{"routeId":"$id","name":"Route","createdAt":"2026-11-16T10:00:00Z","gpx":"$gpx"}""".toByteArray())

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
    assertTrue("the server socket is open", server.isClosed)
    assertEquals("open sockets", 0, accepted.count { !it.isClosed })
    assertEquals("called under the lock", emptyList<String>(), underLock.toList())
    // Whatever else let the test pass, a hook that ran out of its time was not held as long as the test says.
    assertEquals("hooks that were let go by the time limit", 0, logged.count { "AssertionError" in it })
    assertClassesOnly("listener", logged, listOf("link session: ended with something unsent"))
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

/** The watch's end of one connection, for real. After [vanishAt] bytes it reads nothing more and leaves its socket open. */
internal class WatchEnd(
  phone: ListenerEnd,
  stores: WatchStores = WatchStores(),
  identity: Identity = PairingKeys.watch,
  vanishAt: Long = Long.MAX_VALUE,
) : AutoCloseable {
  val vanished = CountDownLatch(1)
  private val ended = CountDownLatch(1)
  private val released = CountDownLatch(1)
  private val closed = CopyOnWriteArrayList<CloseReason>()
  private val socket = phone.connect()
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
  private val clock = TestClock()
  private val driver = SessionDriver(
    input, socket.getOutputStream(), socket::shutdownOutput, socket::close, clock, PATIENT.session, {}, ended::countDown,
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

  fun reason(): CloseReason {
    ended.within("the end of the watch's driver")
    return closed.single()
  }

  override fun close() {
    // Before the read goes on, or a vanished watch would still take its route in.
    socket.close()
    released.countDown()
    ended.within("the end of the watch's driver")
  }
}

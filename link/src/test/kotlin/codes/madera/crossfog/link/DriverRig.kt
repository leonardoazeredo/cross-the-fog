package codes.madera.crossfog.link

import java.io.FilterInputStream
import java.io.FilterOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue

/** The bound on every wait: far over what any test needs on a loaded machine, and under [PATIENT]'s limits, so a test that only ends by a limit it does not name fails. */
const val WAIT_S = 20L

object RealClock : Clock {
  override fun nowMillis() = System.nanoTime() / 1_000_000
}

/** Limits no test should reach unless it sets its own. */
val PATIENT = LinkConfig(60_000, 60_000, 60_000, silenceTimeoutMs = 60_000, closeTimeoutMs = 60_000)

fun CountDownLatch.within(what: String) = assertTrue("$what did not happen in $WAIT_S s", await(WAIT_S, TimeUnit.SECONDS))

fun eventually(what: String, condition: () -> Boolean) {
  val until = RealClock.nowMillis() + WAIT_S * 1000
  while (!condition()) {
    if (RealClock.nowMillis() > until) throw AssertionError("$what did not happen in $WAIT_S s")
    Thread.sleep(2)
  }
}

/** Two sockets joined over 127.0.0.1. */
class Loopback : AutoCloseable {
  val phone: Socket
  val watch: Socket

  init {
    ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
      watch = Socket(server.inetAddress, server.localPort)
      phone = server.accept()
    }
  }

  override fun close() {
    phone.close()
    watch.close()
  }
}

/** A socket's input that knows whether a read is under way and whether the peer's end was read; [before] runs ahead of each read. */
class SeenInput(inner: InputStream) : FilterInputStream(inner) {
  @Volatile var before: () -> Unit = {}
  @Volatile var inRead = false
  @Volatile var sawEnd = false
  @Volatile var bytes = 0L
  @Volatile var thread: Thread? = null

  override fun read(b: ByteArray, off: Int, len: Int): Int {
    thread = Thread.currentThread()
    before()
    inRead = true
    try {
      val n = super.read(b, off, len)
      if (n < 0) sawEnd = true else bytes += n
      return n
    } finally {
      inRead = false
    }
  }
}

/** A socket's output; [send] stands in for the write itself, [flushed] says whether a flush followed the last one. */
class SeenOutput(inner: OutputStream) : FilterOutputStream(inner) {
  @Volatile var send: (ByteArray) -> Unit = { inner.write(it) }
  @Volatile var flushed = false
  @Volatile var thread: Thread? = null

  override fun write(b: ByteArray) {
    thread = Thread.currentThread()
    flushed = false
    send(b)
  }

  override fun flush() {
    super.flush()
    flushed = true
  }
}

/** One driver over one socket, and everything it told the app. The hooks are set before [start] or volatile. */
class DriverEnd(val socket: Socket, config: LinkConfig, make: (ByteStream, LinkEvents) -> SecureSession) : LinkEvents {
  val input = SeenInput(socket.getInputStream())
  val output = SeenOutput(socket.getOutputStream())
  val ready = CountDownLatch(1)
  val closed = CountDownLatch(1)
  val ended = CountDownLatch(1)
  val infos = CopyOnWriteArrayList<CloseInfo>()
  val logged = CopyOnWriteArrayList<String>()

  /** What was not yet done when the end signal came, one entry for each time it came. */
  val atEnd = CopyOnWriteArrayList<List<String>>()

  /** Whether the peer's end had been read when the streams were closed. */
  @Volatile var drained = false
  @Volatile var onReady: () -> Unit = {}
  @Volatile var onClosed: () -> Unit = {}
  @Volatile var onLog: () -> Unit = {}

  /** Runs at each look the driver, not its session, takes at the clock. */
  @Volatile var onClock: () -> Unit = {}
  @Volatile var endOutput: () -> Unit = { socket.shutdownOutput() }
  @Volatile var closeStreams: () -> Unit = { socket.close() }
  @Volatile var onEnd: () -> Unit = {}

  val driver = SessionDriver(
    input,
    output,
    endOutput = { endOutput() },
    closeStreams = {
      drained = input.sawEnd
      closeStreams()
    },
    object : Clock {
      override fun nowMillis() = RealClock.nowMillis().also { onClock() }
    },
    config,
    log = {
      logged += it
      onLog()
    },
    onEnd = {
      atEnd += listOfNotNull(
        "the socket is open".takeIf { !socket.isClosed },
        "the reader runs".takeIf { input.thread?.isAlive == true },
        "the writer runs".takeIf { output.thread?.isAlive == true },
        "closedWith was not heard".takeIf { infos.isEmpty() },
      )
      ended.countDown()
      onEnd()
    },
  ) { make(it, this) }

  fun start() = also { driver.start() }

  override fun ready() {
    ready.countDown()
    onReady()
  }

  override fun closed(reason: CloseReason, itemId: String?) = error("closedWith is what an endpoint calls")

  override fun closedWith(info: CloseInfo) {
    infos += info
    closed.countDown()
    onClosed()
  }

  fun awaitBlockedRead() = eventually("a blocked read") { input.inRead && socket.getInputStream().available() == 0 }

  /**
   * Waits for the end and checks what holds for every end: it came last, and it and [closedWith] came once.
   * Returns why the session closed. [onlyThis] when the peer's driver is still to be ended by the test.
   */
  fun end(onlyThis: Boolean = false): CloseReason {
    ended.within("the end of the driver")
    if (!onlyThis) noDriverThreads()
    assertEquals("what was not done at the end, for each end signal", listOf(emptyList<String>()), atEnd.toList())
    assertEquals("closedWith calls", 1, infos.size)
    return infos.single().reason
  }

  companion object {
    fun noDriverThreads() = eventually("the end of every driver thread") {
      Thread.getAllStackTraces().keys.none { it.name.startsWith("link-") }
    }
  }
}

/** The phone's queue, with a latch for the first delivery; [onNext] runs inside each look at the queue, on the session thread. */
class DriverRoutes(vararg offers: RouteOffer) : PhoneRouteStore {
  private val inner = FakePhoneRoutes().apply { offers.forEach { queue(it) } }
  val delivered = CountDownLatch(1)

  /** The queue as an app sees it: written on one thread, read on the session's. */
  @Volatile var late: RouteOffer? = null
  @Volatile var onNext: () -> Unit = {}

  override fun nextQueued(): RouteOffer? {
    late?.let { inner.queue(it) }
    late = null
    return inner.nextQueued()?.also { onNext() }
  }

  override fun markDelivered(routeId: String, revision: String) = inner.markDelivered(routeId, revision).also { delivered.countDown() }
}

/** The watch's queue, with a latch for the first confirmed walk; [onNext] runs before the walk is handed over and [onDelete] once it is confirmed, on the session thread. */
class DriverOutbox(vararg offers: ActivityOffer) : ActivityOutbox {
  private val inner = FakeOutbox().apply { offers.forEach { queue(it) } }
  val deleted = CountDownLatch(1)
  @Volatile var onNext: () -> Unit = {}
  @Volatile var onDelete: () -> Unit = {}

  override fun next(): ActivityOffer? = inner.next()?.also { onNext() }

  override fun delete(activityId: String) = inner.delete(activityId).also {
    deleted.countDown()
    onDelete()
  }
}

/** A phone and a watch, each with a driver, that hold each other's pins. The stores are read when the sessions are made, so a test sets its own before [start]. */
class DriverPair(
  phoneConfig: LinkConfig = PATIENT,
  watchConfig: LinkConfig = PATIENT,
  val routes: DriverRoutes = DriverRoutes(),
  val outbox: DriverOutbox = DriverOutbox(),
  sink: ActivitySink = FakeSink(),
  watchRoutes: WatchRouteStore = FakeWatchRoutes(),
  phoneRoutes: PhoneRouteStore = routes,
  phonePins: PinStore = MemoryPins(TestKeys.watch.spkiHash()),
  watchPins: PinStore = MemoryPins(TestKeys.phone.spkiHash()),
) : AutoCloseable {
  private val loopback = Loopback()

  /** Runs on the phone's session thread ahead of each TLS record it hands to its driver: a throw stands in for a write that failed there. */
  @Volatile var onPhoneRecord: (ByteArray) -> Unit = {}

  val phone = DriverEnd(loopback.phone, phoneConfig) { raw, events ->
    val watched = object : ByteStream by raw {
      override fun write(bytes: ByteArray) {
        onPhoneRecord(bytes)
        raw.write(bytes)
      }
    }
    Sessions.normalPhone(watched, TestKeys.phone, phonePins, phoneRoutes, sink, RealClock, phoneConfig, events)
  }
  val watch = DriverEnd(loopback.watch, watchConfig) { raw, events ->
    Sessions.normalWatch(raw, TestKeys.watch, watchPins, watchRoutes, outbox, RealClock, watchConfig, events)
  }

  fun start() = also {
    phone.start()
    watch.start()
  }

  fun awaitReady() {
    phone.ready.within("the phone's ready")
    watch.ready.within("the watch's ready")
  }

  override fun close() {
    val running = listOf(phone, watch).any { it.output.thread != null && it.ended.count > 0 }
    loopback.close()
    assertFalse("a test waits for both ends", running)
  }
}

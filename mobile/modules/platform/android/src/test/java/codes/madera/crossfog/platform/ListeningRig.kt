package codes.madera.crossfog.platform

import codes.madera.crossfog.link.ActivityOffer
import codes.madera.crossfog.link.Clock
import codes.madera.crossfog.link.Identity
import codes.madera.crossfog.link.spkiHash
import java.io.File
import java.io.IOException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import javax.crypto.spec.SecretKeySpec
import kotlin.concurrent.thread
import kotlin.concurrent.withLock
import org.junit.Assert.assertEquals

/** From the range for documentation. Whatever address is asked for, the rig binds to 127.0.0.1. */
internal val HOME = InetAddress.getByName("192.0.2.7") as Inet4Address
internal val WORK = InetAddress.getByName("192.0.2.8") as Inet4Address

private const val WORKER = "link-listening"

/** Every line [PhoneListening] may log but for a class. */
private val LISTENING_LINES = listOf(
  "listening: on", "listening: off, left", "listening: off, not paired", "listening: off, no Wi-Fi",
  "listening: port taken", "listening: not announced",
)

/**
 * The phone's end: a [PhoneListening] over a real [PhoneLink] and real sockets, with a hook at each step and a clock that
 * only [advance] moves. [close] has the app leave and checks what holds after every test: the worker is over and nothing
 * got out of it, no two listeners accepted at once, each was closed by the worker, nothing was called under the lock, no
 * key was made, and no log line says more than it may.
 */
internal class ListeningEnd(private val dir: File) : AutoCloseable {
  val logged = CopyOnWriteArrayList<String>()
  val emitted = CopyOnWriteArrayList<Pair<String, String?>>()

  /** Each "paired" the page was told. */
  val pairedSaid = CopyOnWriteArrayList<Boolean>()

  /** Before the page is told the status. */
  @Volatile var onSayStatus: () -> Unit = {}

  /** Each opening that was asked for. */
  val opens = CopyOnWriteArrayList<Pair<Inet4Address, Int>>()
  val servers = CopyOnWriteArrayList<Server>()
  val accepted = CopyOnWriteArrayList<Accepted>()
  val announcements = CopyOnWriteArrayList<Announcement>()
  val watchings = CopyOnWriteArrayList<Watching>()
  @Volatile private var place: Place? = null
  val workers = CopyOnWriteArrayList<Thread>()
  private val faults = CopyOnWriteArrayList<String>()
  private val held = CopyOnWriteArrayList<CountDownLatch>()
  private val opened = CopyOnWriteArrayList<AutoCloseable>()

  @Volatile var hasKey = true
  @Volatile var onLink: () -> Unit = {}

  /** Inside the look at the pairing, once the pin was read. */
  @Volatile var onKeyLook: () -> Unit = {}
  @Volatile var onOpen: (port: Int) -> Unit = {}
  @Volatile var onStart: () -> Unit = {}
  @Volatile var onAnnounce: () -> Unit = {}
  @Volatile var onWithdraw: () -> Unit = {}
  @Volatile var onCloseServer: () -> Unit = {}

  /** By default a watching says where the phone is before its start has returned, the earliest it can. */
  @Volatile var onWatch: (Watching) -> Unit = { it.tell() }
  @Volatile var onWatchingEnds: () -> Unit = {}

  /** On the accept thread, as its last accept throws. */
  @Volatile var onLastAccept: () -> Unit = {}
  @Volatile var onWorker: () -> Unit = {}

  /** On the worker, inside the constructor of any thread it makes. A listener makes its own in its constructor. */
  @Volatile var onNewThread: () -> Unit = {}
  @Volatile var onLog: () -> Unit = {}

  /** On the session's thread, once a walk is stored. */
  @Volatile var onEmit: () -> Unit = {}

  /** Once a file of the link or of its stores is in its place. A throw is a write that failed after that. */
  @Volatile var onSync: () -> Unit = {}

  /** The threads that have asked the hand clock. */
  val askedTheClock: MutableSet<String> = ConcurrentHashMap.newKeySet()

  private val clock = object : Clock {
    @Volatile var now = 1_000_000L

    override fun nowMillis() = now.also { askedTheClock += Thread.currentThread().name }
  }

  private val newThread = object : InheritableThreadLocal<Unit>() {
    override fun childValue(parentValue: Unit) = onNewThread()
  }

  class Accepted : LoopbackSocket() {
    /** Whether its first close was a TCP reset. */
    @Volatile var wasReset = false

    override fun close() {
      if (!isClosed) wasReset = soLinger == 0
      super.close()
    }
  }

  inner class Server : LoopbackServer() {
    /** Its close has returned; `isClosed` is true before that. */
    @Volatile var isGone = false

    override fun accept(): Socket {
      notUnderLock("accept")
      if (!isGone) othersMustBeGone(this, "accepts")
      try {
        return Accepted().also {
          implAccept(it)
          accepted += it
        }
      } catch (e: IOException) {
        onLastAccept()
        throw e
      }
    }

    override fun close() {
      notUnderLock("close the server")
      // The next start waits for this close only because one thread does both.
      if (Thread.currentThread().name != WORKER) faults += "a close off the worker"
      onCloseServer()
      super.close()
      isGone = true
    }

    /** As if something else had closed it: whoever listens on it has not. */
    fun breakDown() = super.close()
  }

  /** The phone on one network. */
  private inner class Place(override val address: Inet4Address) : WifiPlace {
    override fun announce(port: Int, onFailed: () -> Unit): AutoCloseable {
      notUnderLock("announce")
      onAnnounce()
      return Announcement(address, port, onFailed).also { announcements += it }
    }
  }

  /** One watching of Wi-Fi. */
  inner class Watching(private val teller: (WifiPlace?) -> Unit) : AutoCloseable {
    @Volatile var isOpen = true

    /** Says where the phone is, also after the end: Android's thread can be on its way then. */
    fun tell() = teller(place)

    override fun close() {
      notUnderLock("end the watching")
      if (open().isNotEmpty()) faults += "the watching ended before the listener"
      isOpen = false
      onWatchingEnds()
    }
  }

  inner class Announcement(val address: Inet4Address, val port: Int, val onFailed: () -> Unit) : AutoCloseable {
    @Volatile var isOut = true

    override fun close() {
      notUnderLock("withdraw")
      isOut = false
      onWithdraw()
    }
  }

  private val identity = LinkIdentity(
    isPresent = {
      notUnderLock("isPresent")
      onKeyLook()
      hasKey
    },
    load = ::key,
    make = { key().also { faults += "a key was made" } },
    replace = { key().also { faults += "a key was replaced" } },
  )

  private fun key(): Identity {
    notUnderLock("load")
    return PairingKeys.phone
  }

  private val sealKey = SecretKeySpec(ByteArray(32) { 7 }, "AES")

  /** Built as the app builds it, so that what the link has to tell the listener is held here too. */
  val link: PhoneLink by lazy {
    phoneLinkFor(LinkStores({ dir }, { sealKey }, StagingStores(), syncDir = { onSync() }), identity, listening, { logged += it }) { name, payload ->
      notUnderLock("emit")
      if (name == "activityStaged") onEmit()
      if (name == "linkStatus") {
        onSayStatus()
        pairedSaid += payload["paired"] as Boolean
      }
      emitted += name to (payload["routeId"] ?: payload["activityId"]) as String?
    }
  }

  val listening: PhoneListening = PhoneListening(
    link = {
      notUnderLock("link")
      onLink()
      link
    },
    loadIdentity = ::key,
    watchWifi = { tell ->
      notUnderLock("watch Wi-Fi")
      if (watchings.any { it.isOpen }) faults += "two watchings at once"
      Watching(tell).also {
        onWatch(it)
        watchings += it
      }
    },
    clock = clock,
    log = {
      notUnderLock("log")
      logged += it
      onLog()
    },
    openSocket = { address, port ->
      notUnderLock("open")
      opens += address to port
      othersMustBeGone(null, "is opened")
      onOpen(port)
      Server().also { servers += it }
    },
    startListener = {
      notUnderLock("start")
      onStart()
      it.start()
    },
    startThread = { body ->
      notUnderLock("thread")
      onWorker()
      workers += thread(name = WORKER, isDaemon = true) {
        try {
          newThread.set(Unit)
          body()
        } catch (t: Throwable) {
          faults += "out of the worker: ${t.javaClass.simpleName}"
        }
      }
    },
  )

  private fun notUnderLock(what: String) {
    if (listening.lock.isHeldByCurrentThread) faults += "$what under the lock"
  }

  private fun othersMustBeGone(server: Server?, what: String) {
    if (servers.any { it !== server && !it.isGone }) faults += "one $what beside another"
  }

  /** What [PhonePairing] does at its end. */
  fun pair(watch: Identity = PairingKeys.watch) {
    link.pins.put(watch.spkiHash())
    link.state.announce()
  }

  /** The phone's address on Wi-Fi, null for none. The same one again is still the same network. */
  fun addressIs(address: Inet4Address?) {
    if (address != place?.address) place = address?.let(::Place)
    watchings.lastOrNull { it.isOpen }?.tell()
  }

  /** The phone is on another network, where it has the same address, and [teller] says so. */
  fun sameAddressElsewhere(teller: Watching = watchings.last { it.isOpen }) {
    place = Place(place!!.address)
    teller.tell()
  }

  /** All that it takes, and waits until it listens. */
  fun listen() = apply {
    pair()
    addressIs(HOME)
    listening.cameToFront()
    settle()
    assertEquals("listeners", 1, open().size)
  }

  /** Moves the clock and has the worker look at it. */
  fun advance(ms: Long) {
    clock.now += ms
    listening.lock.withLock { listening.changed.signalAll() }
  }

  /**
   * Until the worker has done all that the notes and the clock ask of it: it waits for news, or is over. A note takes it
   * out of the wait in the same step it is left in, so this cannot be true before the worker has looked.
   */
  fun settle() = eventually("the worker at rest") {
    workers.none { it.isAlive } || listening.lock.withLock { listening.lock.hasWaiters(listening.changed) }
  }

  fun open() = servers.filter { !it.isGone }

  /** What [PhoneListening] itself has logged. */
  fun said() = logged.filter { it.startsWith("listening: ") }.map { it.removePrefix("listening: ") }

  fun holdNext(what: String, at: (() -> Unit) -> Unit) = held.holdNext(what, at)

  /** Holds the worker in the middle of a look, with the pin read. */
  fun holdALook(): CountDownLatch {
    val (there, go) = holdNext("the look at the key") { onKeyLook = it }
    listening.pairingMayHaveChanged()
    there.within("the look")
    return go
  }

  fun watch(
    stores: WatchStores = WatchStores(),
    identity: Identity = PairingKeys.watch,
    vanishAt: Long = Long.MAX_VALUE,
    stallAt: Long = Long.MAX_VALUE,
  ): WatchEnd {
    val socket = LoopbackSocket().apply { connect(InetSocketAddress(LOOPBACK, open().single().localPort), 0) }
    return WatchEnd(socket, stores, identity, vanishAt, stallAt).also(opened::add)
  }

  /** A watch in a session that has carried a walk, so it is ready on both ends and waits for no answer. */
  fun servedWatch(walk: String, stores: WatchStores = WatchStores(), identity: Identity = PairingKeys.watch): WatchEnd {
    stores.walks += ActivityOffer(walk, null, "1", "<gpx/>")
    return watch(stores, identity).also {
      event("activityStaged", walk)
      eventually("the walk confirmed") { stores.walks.none { it.activityId == walk } }
    }
  }

  fun event(name: String, id: String) = eventually("$name of an item") { (name to id) in emitted }

  fun queue(id: String, gpx: String = "<gpx/>") =
    link.routes.queue(id, """{"routeId":"$id","name":"Route","createdAt":"2026-11-16T10:00:00Z","gpx":"$gpx"}""".toByteArray())

  /** Whether the route waits in the queue's folder. */
  fun isQueued(id: String) = File(dir, "outbox/$id.bin").exists()

  /** All that the store of walks has in its folder, a file that is half written too. */
  fun staged() = File(dir, "staging").list().orEmpty().toList()

  override fun close() {
    // A test that failed must not leave a hook waiting.
    held.forEach { it.countDown() }
    listening.left()
    advance(PhoneListening.LEFT_MS)
    eventually("the end of the worker") { workers.none { it.isAlive } }
    opened.forEach { it.close() }
    PhoneEnd.noLinkThreads()
    assertEquals("faults", emptyList<String>(), faults.toList())
    assertEquals("open server sockets", 0, open().size)
    assertEquals("announcements left", 0, announcements.count { it.isOut })
    assertEquals("watchings of Wi-Fi left", 0, watchings.count { it.isOpen })
    // Whatever else let the test pass, a hook that ran out of its time was not held as long as the test says.
    assertEquals("hooks that were let go by the time limit", 0, logged.count { "AssertionError" in it })
    assertClassesOnly("listening|listener", logged, LISTENING_LINES + CLOSED_LINES + "link session: ended with something unsent")
  }
}

package codes.madera.crossfog.platform

import codes.madera.crossfog.link.Clock
import codes.madera.crossfog.link.Identity
import codes.madera.crossfog.link.PhoneService
import java.io.IOException
import java.net.BindException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * The phone's place on one Wi-Fi network. It is one object for as long as that network has the address, so another object
 * is another network or another address, also when the address reads the same.
 */
internal interface WifiPlace {
  val address: Inet4Address

  /**
   * Announces the phone's service with [port] on this network only, and returns what takes that back. [onFailed] is for a
   * failure that comes later, from any thread. A throw has announced nothing.
   */
  fun announce(port: Int, onFailed: () -> Unit): AutoCloseable
}

/**
 * Tells the phone's place on Wi-Fi, now and at each change, from any thread and until what it returns is closed. Null is
 * for none; it need not say so when there was none before. A throw has started nothing.
 */
internal typealias WatchWifi = (tell: (WifiPlace?) -> Unit) -> AutoCloseable

/**
 * Decides when the phone listens for its watch, and keeps the [PhoneListener] of the moment: one runs while the app is in
 * front, a watch is paired and the phone has an address on Wi-Fi. It has to stop by itself, as Android cuts an app off
 * the network some seconds after it has left the front.
 *
 * - **The app has left** once it had no started activity for [LEFT_MS], so that one that is only made again cuts no session.
 * - **An unpair and a change of the place always end the listener,** also when all is as before by the time the worker
 *   looks: the sessions of a watch that was unpaired must end. So does a time away that was too long. **A pairing** ends it
 *   only if the stored pin is another one than it was started with.
 * - **A new pairing ends a running session at once,** and so does an unpair, also one that was told to close before. For
 *   that the pin is looked at before the key. All else closes a session politely.
 * - **Wi-Fi is watched** only while the app is in front and a watch is paired. The watching outlives an unpair that leaves a
 *   pin and a change of the place, but not a time away that was too long, and ends after the listener. What it has told goes
 *   with it, and what it still tells is dropped: by the next one the phone can be on another network.
 * - **Each start** has a server socket and a [PhoneListener] of its own, and begins when the old one's `stop` has
 *   returned, so two never accept at once. The old one's sessions may still be ending beside it.
 * - **A look that throws, or finds a pin and no key, proves nothing:** what runs goes on, and nothing is started. Only a pin
 *   that was read, and is another one, ends the listener.
 * - **What fails is tried again** after [RETRY_MS] while the app is in front, or with the next note: such a look,
 *   a start of the listener or of the watching, and a listener that stopped accepting by itself, which is ended with its
 *   sessions first. Not so a failed announcement: that is only logged.
 *
 * [cameToFront], [left], [pairingMayHaveChanged], [unpairAsked] and [wake] may be called from any thread, the main one too.
 * They wait for nothing and never throw. [wake] goes to the listener; each of the others only leaves a note, and none when
 * it brings no news, so when the app was in front already. What [watchWifi] tells is such a note too.
 *
 * All else is done by one daemon thread, the worker, which may block: in the Keystore, on the disk, in the close of a
 * server socket. A stop comes after the step it is in, so a Keystore that hangs holds that up too. The worker starts as
 * the app comes to the front and ends once the app has left, nothing listens and Wi-Fi is not watched, so neither end has
 * to start a thread. After that a note starts one only while a session has not come to its end. One that cannot
 * start is tried again with the next such note or while in front, and not after [RETRY_MS]: no thread is there to wait
 * for that.
 *
 * Lock order: [lock] comes last. It guards the notes and is held to leave, wait for or take them, never across a call into
 * a part, a store, a socket or [log], since each of them can block or come back here.
 *
 * @param link the process's one [PhoneLink]; making it may throw. It is to call [pairingMayHaveChanged] and [unpairAsked].
 *   What it says of the pairing, the key included, is asked for before each start, since it may change at any time.
 * @param loadIdentity this phone's key. It must never make one: the watch trusts the one it was paired with.
 * @param watchWifi called on the worker, as is the close of what it returns, and so is [WifiPlace.announce]. All must return
 *   at once: a stop waits for them.
 * @param clock also that of the sessions. It must not jump when the time is set, and goes on while the phone sleeps.
 * @param log gets fixed words, or the class of what was thrown, nothing else: a bind error's text can hold the address.
 *   Called on any thread.
 * @param openSocket opens the listening socket on that address only; port 0 is any free one. It throws a [BindException]
 *   for a port that is taken.
 */
internal class PhoneListening(
  private val link: () -> PhoneLink,
  private val loadIdentity: () -> Identity,
  private val watchWifi: WatchWifi,
  private val clock: Clock,
  private val log: (String) -> Unit,
  private val openSocket: (address: Inet4Address, port: Int) -> ServerSocket = { address, port -> openServerSocket(address, port) },
  private val startListener: (PhoneListener) -> Unit = PhoneListener::start,
  private val startThread: (() -> Unit) -> Unit = { Thread(it, "link-listening").apply { isDaemon = true }.start() },
) {
  /** Why nothing listens, the first that fits. */
  private enum class Off(val words: String) { LEFT("left"), NOT_PAIRED("not paired"), NO_WIFI("no Wi-Fi") }

  private class Running(val server: ServerSocket, val listener: PhoneListener, val pin: ByteArray) {
    var announcement: AutoCloseable? = null

    /** A note like the others, and under the lock like them. */
    var acceptEnded = false

    /** Its sessions were ended at once. Only the worker uses it. */
    var isCut = false
  }

  /** One watching of Wi-Fi. */
  private class Watching {
    /** Only the worker uses it. */
    var end: AutoCloseable? = null

    /** What it told last. A note, and under the lock. */
    var place: WifiPlace? = null
  }

  /** What the notes come to when the worker takes them. */
  private class Now(
    val inFront: Boolean,
    val awayTooLong: Boolean,
    val endAsked: Boolean,
    val unpaired: Boolean,
    val acceptEnded: Boolean,
  )

  /** With [changed], visible so that a test can see who holds it, and wake the worker when it has moved the clock. */
  internal val lock = ReentrantLock()
  internal val changed = lock.newCondition()

  // The notes. These are read and written under the lock.
  private var inFront = false
  private var leftAt = 0L
  private var awayTooLong = false
  private var endAsked = false
  private var unpaired = false
  private var news = false

  /** Whether there is a worker, under the lock too: a note finds either one that will take it, or none. */
  private var working = false

  // Both are written by the worker, under the lock, and read there or by the worker.
  private var running: Running? = null
  private var watching: Watching? = null

  /** All that have not come to their end, [running] too: a session that was told to close may take a while. */
  private val live = CopyOnWriteArrayList<Running>()

  /** Visible so that a test can see where it listens. */
  internal val server get() = lock.withLock { running }?.server

  // Only the worker uses these, and one is over before the next one starts.
  private var failed = false
  private var failedAt = 0L
  private var said: Off? = Off.LEFT

  /** The first activity was started. */
  fun cameToFront() {
    leaveNote {
      if (inFront) return
      // The worker may not have got to it, and it must not matter whether it has.
      if (isAwayTooLong()) awayTooLong = true
      inFront = true
    }
  }

  /** No started activity is left. */
  fun left() {
    leaveNote {
      if (!inFront) return
      inFront = false
      leftAt = clock.nowMillis()
    }
  }

  /** Something was paired or unpaired, or may have been. */
  fun pairingMayHaveChanged() = leaveNote {}

  /** An unpair was asked for, and its clear of the pin has worked or failed. */
  fun unpairAsked() = leaveNote {
    endAsked = true
    unpaired = true
  }

  /** A route was queued: a session that is open takes it. Without one the next session finds it. */
  fun wake() {
    lock.withLock { running }?.listener?.wake()
  }

  /** From any thread. One that has ended has nothing to say any more. */
  private fun placeIs(place: WifiPlace?, from: Watching) {
    leaveNote {
      if (watching !== from || from.place === place) return
      from.place = place
      endAsked = true
    }
  }

  /** On the accept thread. After a stop it is no news: by then another listener runs, or none. */
  private fun acceptEnded(server: ServerSocket) {
    leaveNote {
      val ended = running?.takeIf { it.server === server } ?: return
      ended.acceptEnded = true
    }
  }

  private inline fun leaveNote(note: () -> Unit) {
    val start = lock.withLock {
      note()
      news = true
      changed.signalAll()
      // With the app away, no worker and no session, nothing is to be done.
      ((inFront || live.isNotEmpty()) && !working).also { if (it) working = true }
    }
    if (start) startWorker()
  }

  private fun startWorker() {
    try {
      startThread(::run)
    } catch (t: Throwable) {
      // The note stays for the next call.
      lock.withLock { working = false }
      say { "listening: ${t.javaClass.simpleName}" }
    }
  }

  // Nothing may get out of this thread: on Android that ends the process, and the listener must have its stop.
  private fun run() {
    while (true) {
      try {
        act(next() ?: return)
      } catch (t: Throwable) {
        failed = true
        failedAt = clock.nowMillis()
        said = null
        say { "listening: ${t.javaClass.simpleName}" }
      }
    }
  }

  /** Waits until there is news or something is due. Null when the app has left and nothing is open, and then the worker is over. */
  private fun next(): Now? = lock.withLock {
    while (!news) {
      if (!inFront && running == null && watching == null) {
        working = false
        return null
      }
      val due = if (!inFront) leftAt + LEFT_MS else if (failed) failedAt + RETRY_MS else null
      val left = due?.let { it - clock.nowMillis() }
      if (left != null && left <= 0) break
      await(left)
    }
    Now(inFront, awayTooLong || isAwayTooLong(), endAsked, unpaired, running?.acceptEnded == true).also {
      news = false
      awayTooLong = false
      endAsked = false
      unpaired = false
    }
  }

  /** Under the lock. */
  private fun isAwayTooLong() = !inFront && clock.nowMillis() - leftAt >= LEFT_MS

  private fun await(ms: Long?) {
    try {
      if (ms == null) changed.await() else changed.await(ms, TimeUnit.MILLISECONDS)
    } catch (e: InterruptedException) {
      // the caller's loop decides
    }
  }

  private fun act(now: Now) {
    failed = false
    // First, since all that follows can block or throw.
    if (now.unpaired) endUnlessFor(null)
    val mustEnd = now.awayTooLong || now.endAsked
    if (mustEnd || now.acceptEnded) stop()
    if (now.awayTooLong) endWatching()
    // The pin before the key, and with the app away the pin alone. A throw is handled like one of the look below.
    if (live.isNotEmpty()) endUnlessFor(link().pins.get())
    if (!now.inFront) {
      if (running == null) isOff(Off.LEFT)
      return
    }
    // What closed its server socket may do so again at once, so this waits like a start that failed.
    if (now.acceptEnded && !mustEnd) throw IOException("nothing accepts any more")
    val link = link()
    val pin = when (val look = link.state.look()) {
      is PairedLook.Paired -> look.pin
      PairedLook.NotPaired -> null
      is PairedLook.CannotTell -> throw look.why
    }
    endUnlessFor(pin)
    // A page that cannot be told must not hold the listening up.
    guarded { link.state.tellMissed(pin != null) }
    if (pin == null) {
      endWatching()
      return isOff(Off.NOT_PAIRED)
    }
    if (watching == null) startWatching()
    if (running != null) return
    // The look can take long, and none of what has come meanwhile may meet a listener that starts on what was before.
    val place = lock.withLock { if (news) return else watching?.place }
    if (place == null) isOff(Off.NO_WIFI) else start(link, place, pin)
  }

  private fun startWatching() {
    val started = Watching()
    // Before the start, since it may tell at once.
    lock.withLock { watching = started }
    try {
      started.end = watchWifi { placeIs(it, started) }
    } catch (t: Throwable) {
      lock.withLock { watching = null }
      throw t
    }
  }

  /** Only when nothing listens any more. It never throws. */
  private fun endWatching() {
    val old = watching ?: return
    lock.withLock { watching = null }
    guarded { old.end?.close() }
  }

  /** Ends at once what serves another watch than the one with [pin], and all when that is null. It never throws. */
  private fun endUnlessFor(pin: ByteArray?) {
    for (old in live) {
      if (old.isCut || old.pin.contentEquals(pin)) continue
      old.isCut = true
      if (old === running) stop(atOnce = true) else guarded { old.listener.stop(atOnce = true) }
    }
  }

  private fun start(link: PhoneLink, place: WifiPlace, pin: ByteArray) {
    val server = open(place.address)
    lateinit var started: Running
    try {
      val listener = PhoneListener(
        server, loadIdentity, link.pins, link.routes, link.sink, link.events, log, onEnd = { live -= started }, clock = clock,
        onAcceptEnd = { acceptEnded(server) },
      )
      started = Running(server, listener, pin)
      live += started
      lock.withLock { running = started }
      startListener(listener)
    } catch (t: Throwable) {
      stop()
      // It may not have come to a listener whose stop closes it.
      guarded(server::close)
      // One that did not start tells no end.
      live.removeIf { it.server === server }
      throw t
    }
    said = null
    say { "listening: on" }
    try {
      started.announcement = place.announce(server.localPort) { say { NOT_ANNOUNCED } }
    } catch (t: Throwable) {
      // A watch that has stored the address still finds the phone, though only on the fixed port.
      say { "listening: ${t.javaClass.simpleName}" }
      say { NOT_ANNOUNCED }
    }
  }

  private fun open(address: Inet4Address): ServerSocket =
    try {
      openSocket(address, PhoneService.PORT)
    } catch (e: BindException) {
      // Also what an address that is gone gives. Then this throws too, and the port was not the reason.
      openSocket(address, 0).also { say { "listening: port taken" } }
    }

  /** Ends the listener, if any, and returns when nothing accepts any more. It never throws. [atOnce] is for its sessions. */
  private fun stop(atOnce: Boolean = false) {
    val old = running ?: return
    lock.withLock { running = null }
    guarded { old.listener.stop(atOnce) }
    // Again, in case that did not come to its close, or the close threw: the next one must not start beside it.
    guarded(old.server::close)
    guarded { old.announcement?.close() }
  }

  private fun isOff(why: Off) {
    if (said == why) return
    said = why
    say { "listening: off, ${why.words}" }
  }

  private inline fun guarded(call: () -> Unit) {
    try {
      call()
    } catch (t: Throwable) {
      say { "listening: ${t.javaClass.simpleName}" }
    }
  }

  private inline fun say(line: () -> String) {
    try {
      log(line())
    } catch (e: Throwable) {
      // what comes after a line matters more than the line
    }
  }

  companion object {
    /** Far less than Android takes to cut the app off, and more than an activity takes to be made again. */
    const val LEFT_MS = 1_000L
    const val RETRY_MS = 10_000L
    private const val NOT_ANNOUNCED = "listening: not announced"
  }
}

/** A server socket on [address] only. A bind that throws leaves nothing open. */
internal fun openServerSocket(address: InetAddress, port: Int, newSocket: () -> ServerSocket = ::ServerSocket): ServerSocket {
  val socket = newSocket()
  try {
    // Before the bind, or it has no effect: the port of a listener that had connections stays taken for a while.
    socket.reuseAddress = true
    socket.bind(InetSocketAddress(address, port))
    return socket
  } catch (t: Throwable) {
    try {
      socket.close()
    } catch (e: Throwable) {
      // what the bind threw is the news
    }
    throw t
  }
}

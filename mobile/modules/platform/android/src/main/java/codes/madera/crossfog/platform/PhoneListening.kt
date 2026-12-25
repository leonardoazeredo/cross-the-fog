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
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Announces the phone's service on the network that has the address, with the port, and returns what takes that back. The
 * last argument is for a failure that comes later, from any thread. A throw has announced nothing.
 */
internal typealias Announce = (address: Inet4Address, port: Int, onFailed: () -> Unit) -> AutoCloseable

/**
 * Decides when the phone listens for its watch, and keeps the [PhoneListener] of the moment: one runs while the app is in
 * front, a watch is paired and the phone has an address on Wi-Fi. It has to stop by itself, as Android cuts an app off
 * the network some seconds after it has left the front.
 *
 * - **The app has left** once it had no started activity for [LEFT_MS], so that one that is only made again cuts no session.
 * - **An unpair and a change of the address always end the listener,** also when all is as before by the time the worker
 *   looks: the sessions of a watch that was unpaired must end, and the same address can come back on another network.
 *   So does a time away that was too long. **A pairing** ends it only if the stored pin is another one than it was
 *   started with.
 * - **Each start** has a server socket and a [PhoneListener] of its own, and begins when the old one's `stop` has
 *   returned, so two never accept at once. The old one's sessions may still be ending beside it.
 * - **A look that throws proves nothing:** the listener that runs goes on, and none is started. Only a pin that was read
 *   before the throw, and is another one, ends it.
 * - **What fails is tried again** after [RETRY_MS] while the app is in front, or with the next note: such a look,
 *   a start, and a listener that stopped accepting by itself, which is ended with its sessions first. Not so a failed
 *   announcement: that is only logged.
 *
 * [cameToFront], [left], [addressIs], [pairingMayHaveChanged], [unpairAsked] and [wake] may be called from any thread,
 * the main one too. They wait for nothing and never throw. [wake] goes to the listener; each of the others only leaves a
 * note, and none when it brings no news, so when the app was in front already or the address is the same.
 *
 * All else is done by one daemon thread, the worker, which may block: in the Keystore, on the disk, in the close of a
 * server socket. A stop comes after the step it is in, so a Keystore that hangs holds that up too. The worker starts as
 * the app comes to the front and ends once the app has left and nothing listens, so a stop never has to start a thread.
 * One that cannot start is tried again with the next note while in front and not after [RETRY_MS]: no thread is there to
 * wait for that.
 *
 * Lock order: [lock] comes last. It guards the notes and is held to leave, wait for or take them, never across a call into
 * a part, a store, a socket or [log], since each of them can block or come back here.
 *
 * @param link the process's one [PhoneLink]; making it may throw. It is to call [pairingMayHaveChanged] and [unpairAsked].
 *   What it says of the pairing, the key included, is asked for before each start, since it may change at any time.
 * @param loadIdentity this phone's key. It must never make one: the watch trusts the one it was paired with.
 * @param announce called on the worker, like the close of what it returns. Both must return at once: a stop waits for them.
 * @param clock also that of the sessions. It must not jump when the time is set.
 * @param log gets fixed words, or the class of what was thrown, nothing else: a bind error's text can hold the address.
 *   Called on any thread.
 * @param openSocket opens the listening socket on that address only; port 0 is any free one. It throws a [BindException]
 *   for a port that is taken.
 */
internal class PhoneListening(
  private val link: () -> PhoneLink,
  private val loadIdentity: () -> Identity,
  private val announce: Announce,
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
  }

  /** What the notes come to when the worker takes them. */
  private class Now(val inFront: Boolean, val mayRunOn: Boolean, val acceptEnded: Boolean, val address: Inet4Address?)

  /** With [changed], visible so that a test can see who holds it, and wake the worker when it has moved the clock. */
  internal val lock = ReentrantLock()
  internal val changed = lock.newCondition()

  // The notes. These are read and written under the lock.
  private var inFront = false
  private var leftAt = 0L
  private var address: Inet4Address? = null
  private var endAsked = false
  private var news = false

  /** Whether there is a worker, under the lock too: a note finds either one that will take it, or none. */
  private var working = false

  /** Written by the worker, under the lock, and read there or by the worker. */
  private var running: Running? = null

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
      if (!mayRunOn()) endAsked = true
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

  /** The phone's own address on Wi-Fi, null when it has none. On another network it may be the same: then null comes first. */
  fun addressIs(address: Inet4Address?) {
    leaveNote {
      if (address == this.address) return
      this.address = address
      endAsked = true
    }
  }

  /** Something was paired or unpaired, or may have been. */
  fun pairingMayHaveChanged() = leaveNote {}

  /** An unpair was asked for, and its clear of the pin has worked or failed. */
  fun unpairAsked() = leaveNote { endAsked = true }

  /** A route was queued: a session that is open takes it. Without one the next session finds it. */
  fun wake() {
    lock.withLock { running }?.listener?.wake()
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
      // With the app away and no worker, nothing listens and nothing is to be done.
      (inFront && !working).also { if (it) working = true }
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

  /** Waits until there is news or something is due. Null when the app has left and nothing listens, and then the worker is over. */
  private fun next(): Now? = lock.withLock {
    while (!news) {
      if (!inFront && running == null) {
        working = false
        return null
      }
      val due = if (!inFront) leftAt + LEFT_MS else if (failed) failedAt + RETRY_MS else null
      val left = due?.let { it - clock.nowMillis() }
      if (left != null && left <= 0) break
      await(left)
    }
    Now(inFront, !endAsked && mayRunOn(), running?.acceptEnded == true, address).also {
      news = false
      endAsked = false
    }
  }

  /** Under the lock. */
  private fun mayRunOn() = inFront || clock.nowMillis() - leftAt < LEFT_MS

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
    if (!now.mayRunOn || now.acceptEnded) stop()
    if (!now.inFront) {
      if (running == null) isOff(Off.LEFT)
      return
    }
    // What closed its server socket may do so again at once, so this waits like a start that failed.
    if (now.mayRunOn && now.acceptEnded) throw IOException("nothing accepts any more")
    val link = link()
    val pin = when (val look = link.state.look()) {
      is PairedLook.Paired -> look.pin
      PairedLook.NotPaired -> null
      is PairedLook.CannotTell -> {
        // The old watch's session must not wait for a Keystore that answers.
        look.pin?.let(::endUnlessFor)
        throw look.why
      }
    }
    endUnlessFor(pin)
    if (running != null) return
    if (pin == null) return isOff(Off.NOT_PAIRED)
    val address = now.address ?: return isOff(Off.NO_WIFI)
    // The look can take long, and none of what has come meanwhile may meet a listener that starts on what was before.
    if (lock.withLock { news }) return
    start(link, address, pin)
  }

  private fun endUnlessFor(pin: ByteArray?) {
    if (running?.pin?.contentEquals(pin) == false) stop()
  }

  private fun start(link: PhoneLink, address: Inet4Address, pin: ByteArray) {
    val server = open(address)
    val started = try {
      val listener = PhoneListener(
        server, loadIdentity, link.pins, link.routes, link.sink, link.events, log, onEnd = {}, clock = clock,
        onAcceptEnd = { acceptEnded(server) },
      )
      Running(server, listener, pin).also {
        lock.withLock { running = it }
        startListener(listener)
      }
    } catch (t: Throwable) {
      stop()
      // It may not have come to a listener whose stop closes it.
      guarded(server::close)
      throw t
    }
    said = null
    say { "listening: on" }
    try {
      started.announcement = announce(address, server.localPort) { say { NOT_ANNOUNCED } }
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

  /** Ends the listener, if any, and returns when nothing accepts any more. It never throws. */
  private fun stop() {
    val old = running ?: return
    lock.withLock { running = null }
    guarded(old.listener::stop)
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

package codes.madera.crossfog.platform

import codes.madera.crossfog.link.ActivityOffer
import codes.madera.crossfog.link.ActivitySink
import codes.madera.crossfog.link.ByteStream
import codes.madera.crossfog.link.Clock
import codes.madera.crossfog.link.CloseInfo
import codes.madera.crossfog.link.Identity
import codes.madera.crossfog.link.LinkConfig
import codes.madera.crossfog.link.LinkEvents
import codes.madera.crossfog.link.PhoneRouteStore
import codes.madera.crossfog.link.PinStore
import codes.madera.crossfog.link.RouteOffer
import codes.madera.crossfog.link.SaveResult
import codes.madera.crossfog.link.SecureSession
import codes.madera.crossfog.link.SessionDriver
import codes.madera.crossfog.link.Sessions
import codes.madera.crossfog.link.WifiLimits
import java.io.IOException
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

internal typealias NewPhoneSession = (ByteStream, Identity, PinStore, PhoneRouteStore, ActivitySink, Clock, LinkConfig, LinkEvents) -> SecureSession

/**
 * Takes the watch's connections and runs a normal session on each. Any host on the network can connect, and only the
 * session's handshake tells the paired watch from the others: until a connection is ready it is a stranger.
 *
 * - **The newest watch wins.** A ready connection ends every ready one that was accepted before it: the watch has come
 *   back, and the old session would wait minutes for it. The order is that of accepting, because a connection the watch
 *   has given up can still turn ready from bytes that had arrived; such a one ends itself.
 * - **At most [MAX_STRANGERS] strangers**, each counted until its driver has ended. One more ends the oldest, and is
 *   served once a place is free. A ready connection takes none of these places.
 * - **From the moment it is told to close**, by either rule or by [stop], a connection begins no store of a walk and no
 *   offer of a route, whatever had arrived: the pin is read in the handshake only, and an unpair or another pairing may
 *   be why. The watch keeps the walk. A store that is under way finishes.
 * - **A new pairing ends a running session at once,** and so does an unpair: that is [stop] with `atOnce`.
 *
 * One daemon thread accepts. Everything about one connection, the load of the key too, happens on that connection's own
 * threads, so a slow Keystore or a slow host holds up the accepting only while every stranger's place is taken.
 *
 * [wake] and [stop] may be called from any thread, also from inside a store or an event. The one exception is that [stop]
 * must not be called on the main thread, as it can block. [events], [routes], [sink] and [loadIdentity] are called on the
 * connections' session threads, at times on two at once.
 *
 * Lock order: [lock] comes last. It is held to look at the connections and to decide, never across a call into a socket,
 * a driver, a store, an event, [log], [onEnd] or [onAcceptEnd], since each of them can block or come back here.
 *
 * @param server closed by [stop]. If something else closes it, that is logged, no connection is
 *   taken any more, which [onAcceptEnd] tells, and those there run on.
 * @param loadIdentity this phone's key, asked for again for each connection. It must never make one: the watch trusts the
 *   one it was paired with.
 * @param pins with [routes], [sink] and [events], those of the process's one [PhoneLink]. Whether the phone is paired is
 *   the caller's to ask; without a pin every connection is refused.
 * @param log gets a role and the class of what was thrown, the reason a session closed for, or a fixed line of the
 *   driver's, nothing else.
 * @param onEnd called once, after [start], when nothing is accepted any more and no driver is left.
 * @param onAcceptEnd called once, after [start], when nothing is accepted any more, on the accept thread. It comes after a
 *   [stop] as well, and before [onEnd].
 */
internal class PhoneListener(
  private val server: ServerSocket,
  private val loadIdentity: () -> Identity,
  private val pins: PinStore,
  private val routes: PhoneRouteStore,
  private val sink: ActivitySink,
  private val events: LinkEvents,
  private val log: (String) -> Unit,
  private val onEnd: () -> Unit,
  private val config: LinkConfig = WifiLimits.PHONE,
  private val clock: Clock = MonotonicClock,
  private val acceptPauseMs: Long = 1_000,
  private val newSession: NewPhoneSession = Sessions::normalPhone,
  private val startDriver: (SessionDriver) -> Unit = SessionDriver::start,
  private val onAcceptEnd: () -> Unit = {},
) {
  /** Visible so that a test can see who holds it. */
  internal val lock = ReentrantLock()
  private val changed = lock.newCondition()

  /** Those whose driver has not ended, in the order they were accepted. */
  private val connections = mutableListOf<Connection>()
  private var stopped = false
  private var accepting = true

  // One thread, so that a second start throws: it would be a second loop with an end signal of its own.
  private val acceptor = Thread(::run, "link-listener").apply { isDaemon = true }

  /**
   * Starts to accept; once only. If the first call throws, nothing runs and the server socket is still the caller's to
   * close; a second one throws while the listener runs on.
   */
  fun start() = acceptor.start()

  /** A route was queued. Without a ready session it does nothing: the next one finds the route. */
  fun wake() {
    lock.withLock { connections.lastOrNull { it.ready && !it.told } }?.driver?.wake()
  }

  /**
   * Ends the listener and its sessions, and returns without waiting for their end, which [onEnd] tells. A stranger's
   * socket is closed at once; a ready session closes politely, unless it is to end [atOnce]. A second call with that
   * ends also what the first one has left to end by itself. Not for the main thread: the close of a server socket
   * that is in `accept` can block, seen on macOS for ten seconds and more.
   */
  fun stop(atOnce: Boolean = false) {
    val (polite, others) = lock.withLock {
      stopped = true
      changed.signalAll()
      connections.onEach { it.told = true }.partition { it.ready && !atOnce }
    }
    polite.forEach { it.driver.close() }
    others.forEach { cut(it, reset = atOnce) }
    // Last, so that nothing it does can keep a session running.
    guarded(server::close)
  }

  private fun run() {
    while (!lock.withLock { stopped }) {
      val socket = try {
        server.accept()
      } catch (t: Throwable) {
        if (lock.withLock { stopped }) break
        note(t)
        if (server.isClosed) break
        pause()
        continue
      }
      serve(socket)
    }
    guarded(onAcceptEnd)
    val last = lock.withLock {
      accepting = false
      connections.isEmpty()
    }
    if (last) guarded(onEnd)
  }

  /** What makes an accept fail, too many open files say, does not pass at once, and the loop must not spin on it. */
  private fun pause() = lock.withLock {
    var left = acceptPauseMs * 1_000_000
    try {
      while (!stopped && left > 0) left = changed.awaitNanos(left)
    } catch (e: InterruptedException) {
      // the loop goes on
    }
  }

  private fun serve(socket: Socket) {
    var connection: Connection? = null
    try {
      connection = Connection(socket)
      // Last, because once it has returned only the driver's end may remove the connection.
      if (admit(connection)) startDriver(connection.driver) else guarded(socket::close)
    } catch (t: Throwable) {
      note(t)
      guarded(socket::close)
      connection?.let(::remove)
    }
  }

  /**
   * Gives [connection] a stranger's place, for which the oldest stranger has to go when all are taken; false when the
   * listener was stopped. It waits for that one's end: the places would be no limit if a flood could add drivers faster
   * than they end, as it could while the Keystore hangs.
   */
  private fun admit(connection: Connection): Boolean {
    while (true) {
      val oldest = lock.withLock {
        if (stopped) return false
        val strangers = connections.filterNot { it.ready }
        if (strangers.size < MAX_STRANGERS) return connections.add(connection)
        val first = strangers.first()
        if (first.told) {
          changed.awaitUninterruptibly()
          null
        } else {
          first.also { it.told = true }
        }
      }
      oldest?.let(::cut)
    }
  }

  /**
   * Ends a connection with no wait for a polite close. Its driver alone would wait for the end of its stream, and a silent
   * host never gives one. [reset] is for an end at once: the close is then a TCP reset.
   */
  private fun cut(connection: Connection, reset: Boolean = false) {
    connection.driver.close()
    if (reset) guarded { connection.socket.setSoLinger(true, 0) }
    guarded(connection.socket::close)
  }

  private fun remove(connection: Connection) {
    val last = lock.withLock {
      changed.signalAll()
      connections.remove(connection) && connections.isEmpty() && !accepting
    }
    if (last) guarded(onEnd)
  }

  private inner class Connection(val socket: Socket) : LinkEvents by events, PhoneRouteStore by routes, ActivitySink {
    // Both are read and written under the lock.
    var ready = false

    /** It was told to close, by whichever rule. */
    var told = false

    val driver = SessionDriver(
      socket.getInputStream(), socket.getOutputStream(), socket::shutdownOutput, socket::close,
      clock, config, log, onEnd = { remove(this) },
    ) { raw -> newSession(raw, loadIdentity(), pins, this, this, clock, config, this) }

    override fun ready() {
      val over = lock.withLock {
        ready = true
        // A stranger's place is free.
        changed.signalAll()
        // Without this one if it was told to close: it then replaces nothing.
        val served = connections.filter { it.ready && !it.told }
        (if (served.lastOrNull() === this) served - this else listOf(this)).onEach { it.told = true }
      }
      over.forEach { it.driver.close() }
      events.ready()
    }

    override fun closedWith(info: CloseInfo) {
      say { "listener: closed ${info.reason}" }
      events.closedWith(info)
    }

    /**
     * Nothing for a session that is to close: it looks at the queue once more right after [ready], and a route offered on
     * a connection that is gone would count as one the watch did not confirm. Asked again after the read, which can wait
     * for the outbox and takes a whole file.
     */
    override fun nextQueued(): RouteOffer? = if (isTold()) null else routes.nextQueued().takeUnless { isTold() }

    /** The watch keeps a walk whose store throws, and sends it again. */
    override fun store(offer: ActivityOffer): SaveResult {
      if (isTold()) throw IOException("the session is over")
      return sink.store(offer)
    }

    private fun isTold() = lock.withLock { told }
  }

  private inline fun guarded(call: () -> Unit) {
    try {
      call()
    } catch (t: Throwable) {
      note(t)
    }
  }

  private fun note(t: Throwable) = say { "listener: ${t.javaClass.simpleName}" }

  private inline fun say(line: () -> String) {
    try {
      log(line())
    } catch (e: Throwable) {
      // what comes after a line matters more than the line
    }
  }

  companion object {
    const val MAX_STRANGERS = 3
  }
}

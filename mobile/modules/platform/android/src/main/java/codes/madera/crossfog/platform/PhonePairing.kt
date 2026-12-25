package codes.madera.crossfog.platform

import codes.madera.crossfog.link.ByteStream
import codes.madera.crossfog.link.Clock
import codes.madera.crossfog.link.CloseInfo
import codes.madera.crossfog.link.CloseReason
import codes.madera.crossfog.link.Identity
import codes.madera.crossfog.link.LinkConfig
import codes.madera.crossfog.link.LinkEvents
import codes.madera.crossfog.link.PinStore
import codes.madera.crossfog.link.QrPayload
import codes.madera.crossfog.link.SecureSession
import codes.madera.crossfog.link.SessionDriver
import codes.madera.crossfog.link.Sessions
import codes.madera.crossfog.link.TlsFailure
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * How long each step of a pairing may take, about 50 s in all. Guesses until a real device has run it. The
 * defaults of [LinkConfig] leave room for a 16 MiB walk, and a user is watching this.
 */
internal class PairingLimits(
  val connectTimeoutMs: Int = 5_000,
  val session: LinkConfig = LinkConfig(
    handshakeTimeoutMs = 10_000,
    helloTimeoutMs = 10_000,
    confirmTimeoutMs = 10_000,
    closeTimeoutMs = 5_000,
  ),
)

/** How a pairing can fail: the code JS gets and a fixed text, which says nothing of what was scanned or thrown. */
internal enum class PairFailureKind(val code: String, val text: String) {
  /** The text is not a pairing code this version reads. */
  INVALID_QR("ERR_INVALID_QR", "invalid pairing code"),

  /** The code asks for Bluetooth, which the phone does not speak yet. */
  NO_TRANSPORT("ERR_NO_TRANSPORT", "no transport"),

  /** Another pairing is running. */
  BUSY("ERR_PAIR_BUSY", "a pairing is running"),

  /** No connection to the watch: refused, or none in time. */
  UNREACHABLE("ERR_PAIR_UNREACHABLE", "the watch cannot be reached"),

  /** The watch did not take the code: wrong, used or expired. */
  REFUSED("ERR_PAIR_REFUSED", "the watch refused the code"),

  /** What answered does not hold the key the code names. */
  WRONG_WATCH("ERR_PAIR_WRONG_WATCH", "not the watch of this code"),

  /** The watch was connected and did not answer in time. */
  TIMEOUT("ERR_PAIR_TIMEOUT", "the watch did not answer in time"),

  /** By the user or by an unpair. The watch may have stored this phone's key all the same. */
  CANCELLED("ERR_PAIR_CANCELLED", "the pairing was cancelled"),

  /** Anything else. The watch may have stored this phone's key all the same. */
  FAILED("ERR_PAIR_FAILED", "the pairing failed"),
}

internal object MonotonicClock : Clock {
  override fun nowMillis() = System.nanoTime() / 1_000_000
}

internal typealias NewPairingSession = (ByteStream, Identity, QrPayload, PinStore, Clock, LinkConfig, LinkEvents) -> SecureSession

/**
 * Pairs with a watch that listens, one attempt at a time. [cancel], [unpair], the calling thread and the session's
 * thread meet in one place, the attempt's outcome, which only changes under [lock]:
 *
 * - the first of a cancel, a failure and the session's end decides it, and a cancel no longer counts once the pin
 *   store was asked to write: a write that fails can have replaced the pin all the same;
 * - an [unpair] overrides any of them until the attempt has ended;
 * - a decided attempt can store no pin.
 *
 * Neither end can take back what the other holds: the watch stores this phone's key first, so after a cancel or a
 * failure it may trust this phone although this phone does not trust it (`link/README.md`, "Pairing").
 *
 * Lock order: [lock] first, the [pins]' monitor second. The pin store asks the Keystore while it holds its monitor
 * ([PinStore.clearIfStale]), so [LinkIdentity.isPresent] must not come back here. Nothing is emitted, connected or waited
 * for under [lock], but a store that waits for its monitor makes a [cancel] wait too.
 *
 * @param pins the process's one pin store, or one that hands everything on to it.
 * @param identity this phone's key. One is made only after it was said to be absent, or with no pin stored.
 * @param announce tells the page the link status as it is stored now.
 * @param log gets a role and the class of what was thrown, nothing else: a connect error's text holds the watch's address.
 */
internal class PhonePairing(
  private val pins: PinStore,
  private val identity: LinkIdentity,
  private val announce: () -> Unit,
  private val log: (String) -> Unit,
  private val limits: PairingLimits = PairingLimits(),
  private val clock: Clock = MonotonicClock,
  private val newSocket: () -> Socket = ::Socket,
  private val newSession: NewPairingSession = Sessions::pairingPhone,
  private val startDriver: (SessionDriver) -> Unit = SessionDriver::start,
) {
  /** Visible so that a test can hold a thread at it and see who holds it. */
  internal val lock = ReentrantLock()
  private var current: Attempt? = null

  /**
   * Pairs with the watch whose code is [qr], and tells [onOutcome] once how it went: null when paired. It returns when
   * the session runs or the attempt is over, so it blocks for the Keystore and the connect, and [onOutcome] is called
   * on this thread or on the session's. An attempt that ended has freed the slot by then, and the page has heard the
   * status if the pin store was asked to write and the status can be read; no other end is announced. An old pin whose
   * key is gone is cleared and announced at the start, whatever the end. An [unpair] while the last status goes out finds
   * no attempt any more: the outcome is still paired, and the last status, which says not paired, is the true one.
   */
  fun pair(qr: String, onOutcome: (PairFailureKind?) -> Unit) {
    val payload = QrPayload.parse(qr) ?: return onOutcome(PairFailureKind.INVALID_QR)
    if (payload.hint == BLUETOOTH_HINT) return onOutcome(PairFailureKind.NO_TRANSPORT)
    val address = tcpAddress(payload.hint) ?: return onOutcome(PairFailureKind.INVALID_QR)
    val attempt = Attempt(onOutcome)
    val taken = lock.withLock {
      if (current == null) current = attempt
      current === attempt
    }
    if (!taken) return onOutcome(PairFailureKind.BUSY)
    try {
      attempt.start(payload, address)
    } catch (t: Throwable) {
      attempt.abandon(t)
    }
  }

  /**
   * Ends the running attempt, if any, without waiting for its end, so the next [pair] can still be busy. One that has
   * begun to write its pin, or whose session has failed, reports what became of it. A call of [pair] that has not begun
   * is not ended. It may wait for a write of the pin that is under way, and that write for a status that asks the
   * Keystore.
   */
  fun cancel() {
    val attempt = lock.withLock {
      current?.also { if (!it.writeAsked) it.decide(PairFailureKind.CANCELLED) }
    }
    attempt?.shut()
  }

  /**
   * Ends the running attempt, if any, and clears the pin in one step, so an attempt cannot store its pin after the
   * clear. Throws what the clear throws; the attempt is ended all the same.
   */
  fun unpair() {
    var ended: Attempt? = null
    try {
      lock.withLock {
        ended = current?.also { it.outcome = Outcome(PairFailureKind.CANCELLED) }
        pins.clear()
      }
    } finally {
      ended?.shut()
    }
  }

  private class Outcome(val failure: PairFailureKind?)

  /** Goes no further than [Attempt.abandon]: the attempt was cancelled or unpaired between two steps. */
  private class DecidedException : Exception()

  /** [connectError] is not its cause, whose text an exception takes into its own: this one's holds the address. */
  private class UnreachableException(val connectError: Exception) : Exception()

  private inner class Attempt(private val onOutcome: (PairFailureKind?) -> Unit) : LinkEvents, PinStore by pins {
    // All but the session are read and written under the lock.
    var outcome: Outcome? = null
    var writeAsked = false
    private var socket: Socket? = null
    private var driver: SessionDriver? = null

    // Only the session's thread uses it.
    private var session: SecureSession? = null

    fun start(qr: QrPayload, address: InetSocketAddress) {
      // Outside anything that catches: a pin that cannot be read is not one that is not there.
      val key = if (pins.get() == null) keyWithoutAPin() else keyBesideAPin()
      val socket = newSocket()
      goOn { this.socket = socket }
      try {
        socket.connect(address, limits.connectTimeoutMs)
      } catch (e: Exception) {
        throw UnreachableException(e)
      }
      val driver = SessionDriver(
        socket.getInputStream(), socket.getOutputStream(), socket::shutdownOutput, socket::close,
        clock, limits.session, log, onEnd = ::finish,
      ) { raw -> newSession(raw, key, qr, this, clock, limits.session, this).also { session = it } }
      // Known before it runs: a cancel from here on goes to the driver, which hears a close asked for before its start.
      goOn { this.driver = driver }
      // Last, because once it has returned only the driver's end may end the attempt.
      startDriver(driver)
    }

    /**
     * The key when no pin is stored: one that does not load, or whose look throws, is replaced, since a process killed
     * while the first key was made (Android 10 and 11) leaves a key without a certificate, which would fail every
     * pairing from then on. Nothing on this phone relies on a key with no pin beside it, and no pin can come meanwhile:
     * only [put] of the one running attempt stores one, and this attempt has no session yet. A Keystore that is down
     * fails at the making too. An [Error] says nothing of the key, so it makes none.
     */
    private fun keyWithoutAPin(): Identity {
      try {
        if (identity.isPresent()) return identity.load()
      } catch (e: Exception) {
        log("pairing key not usable: ${e.javaClass.simpleName}")
        return identity.replace()
      }
      return identity.make()
    }

    /**
     * The key when a pin is stored. Only an "absent" may lead to a new key here. A load that finds none after a
     * "present" is a Keystore that failed, and a new key would replace a good one and leave the old pin reading as paired.
     *
     * An old pin whose key is absent is cleared: without the key it is a pairing in name only, and the key made next
     * would make it read as a working one. Not under the lock, as it waits for the Keystore. Throws, and so ends the
     * attempt before a key is made, when the Keystore cannot say or the clear fails.
     */
    private fun keyBesideAPin(): Identity {
      var absent = false
      try {
        pins.clearIfStale { (!identity.isPresent()).also { absent = it } }
      } finally {
        // Also after a clear that threw: it may have removed the pin before that.
        if (absent) announce()
      }
      return if (absent) identity.make() else identity.load()
    }

    /** Notes what [step] has made, so that a cancel or the cleanup finds it, and stops here if the attempt is decided. */
    private inline fun goOn(step: () -> Unit) = lock.withLock {
      step()
      if (outcome != null) throw DecidedException()
    }

    /** The first to decide wins. Under the lock. */
    fun decide(failure: PairFailureKind?) {
      if (outcome == null) outcome = Outcome(failure)
    }

    /** Ends whatever runs, from any thread and without waiting for the end. Not under the lock: a socket's close may block. */
    fun shut() {
      val (driver, socket) = lock.withLock { driver to socket }
      if (driver != null) driver.close() else close(socket)
    }

    /** The end of an attempt whose driver does not run. */
    fun abandon(why: Throwable) {
      val news = lock.withLock {
        (outcome == null).also { decide(if (why is UnreachableException) PairFailureKind.UNREACHABLE else PairFailureKind.FAILED) }
      }
      // Not after a cancel: the connect fails then because this end closed the socket.
      if (news) note(if (why is UnreachableException) why.connectError else why)
      close(lock.withLock { socket })
      finish()
    }

    /** Frees the slot and reports. Called once: by the driver's end if the driver ran, else by [abandon]. */
    private fun finish() {
      val ended = lock.withLock {
        // An end that no closedWith came before is a failure.
        decide(PairFailureKind.FAILED)
        current = null
        outcome!!
      }
      try {
        // Asked, and not stored: a store can fail after its rename.
        if (lock.withLock { writeAsked }) announce()
      } catch (t: Throwable) {
        note(t)
      }
      onOutcome(ended.failure)
    }

    /**
     * What the session stores its pin through. One step with the look at the outcome, so no pin comes after a cancel
     * or an unpair. It throws then, because a return would end the session as paired.
     */
    override fun put(pin: ByteArray) = lock.withLock {
      if (outcome != null) throw IOException("the pairing is over")
      writeAsked = true
      pins.put(pin)
    }

    override fun ready() = Unit

    override fun closed(reason: CloseReason, itemId: String?) = Unit

    /** Notes how the session ended. The last message may still be in the driver's queue, so nothing is reported yet. */
    override fun closedWith(info: CloseInfo) {
      val failure = when (info.reason) {
        CloseReason.PAIRING_COMPLETE -> null
        CloseReason.PAIRING_REFUSED -> PairFailureKind.REFUSED
        CloseReason.TIMEOUT -> PairFailureKind.TIMEOUT
        else -> if (session?.failure == TlsFailure.PIN) PairFailureKind.WRONG_WATCH else PairFailureKind.FAILED
      }
      lock.withLock { decide(failure) }
    }

    private fun close(socket: Socket?) {
      try {
        socket?.close()
      } catch (e: Exception) {
        note(e)
      }
    }

    private fun note(t: Throwable) = log("pairing: ${t.javaClass.simpleName}")
  }

  private companion object {
    const val BLUETOOTH_HINT = "rfcomm"

    /** The address of a `tcp:` hint whose shape [QrPayload] has checked, or null for a number out of range. Made from the four bytes, so no name is ever looked up. */
    fun tcpAddress(hint: String): InetSocketAddress? {
      val (host, portText) = hint.removePrefix("tcp:").split(':')
      val octets = host.split('.').map { it.toInt() }
      val port = portText.toInt()
      if (octets.any { it > 255 } || port !in 1..65_535) return null
      return InetSocketAddress(InetAddress.getByAddress(ByteArray(4) { octets[it].toByte() }), port)
    }
  }
}

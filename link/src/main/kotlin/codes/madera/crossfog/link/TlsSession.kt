package codes.madera.crossfog.link

import java.io.IOException
import java.nio.ByteBuffer
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLEngineResult

/** How a TLS session ended, for the layer above. Never carries exception text. */
enum class TlsEnd(val reason: CloseReason) {
  /** The peer sent close_notify. */
  CLEAN(CloseReason.PEER_CLOSED),

  /** The stream ended after the handshake with no close_notify and no alert: a lost connection, though a refusal whose alert was lost looks the same. */
  TRUNCATED(CloseReason.TLS_TRUNCATED),

  /**
   * A client that had finished its handshake got an alert before the peer said anything: most likely the server does
   * not trust it. Not certain, since the engine says of an alert, of a record it cannot read and of a write that
   * failed only that something threw, and a server that could not read its pin sends an alert too (seen on the JVM's TLS only).
   */
  REFUSED(CloseReason.TLS_REFUSED),

  /** The handshake or a record failed. */
  FAILED(CloseReason.TLS_FAILED),

  /** The handshake did not finish in time. */
  TIMEOUT(CloseReason.TIMEOUT),
}

/**
 * What a [TlsSession] tells the endpoint above it. Called from the thread that calls the session, one at a time.
 * What one of these throws is not a failure of TLS: it goes out, as it is, to whoever called the session, which
 * must then close it, as the session may not have ended.
 */
interface TlsListener {
  /** The handshake finished and the protocol is TLS 1.3. Nothing above this layer has seen a byte before. */
  fun onSecure()

  /** Decrypted bytes, in pieces of any size. */
  fun onPlain(bytes: ByteArray, offset: Int, length: Int)

  /** Called once; no byte follows it. */
  fun onEnd(end: TlsEnd)
}

/**
 * TLS between a transport and an [Endpoint], on an [SSLEngine] and no threads. The caller feeds
 * transport bytes to [onBytes] and an end of the transport to [onTransportClosed], and calls
 * [tick] when [nextDeadline] has passed, like an endpoint. The endpoint writes through this object
 * as its [ByteStream]: each TLS record goes to [raw] as soon as it is made, so the write waits only
 * as long as [raw] does, and [raw] must not wait for the peer to read (see [ByteStream]).
 *
 * The engine's delegated tasks run inline. The caller opens its [Endpoint] in [TlsListener.onSecure]
 * and not before: a plaintext write earlier throws.
 */
class TlsSession(
  private val raw: ByteStream,
  private val engine: SSLEngine,
  private val trust: PinningTrustManager,
  private val clock: Clock,
  private val config: LinkConfig,
  private val listener: TlsListener,
) : ByteStream {
  private var deadline = 0L
  private var started = false
  private var secured = false
  private var ended = false
  private var sawPlain = false
  private var closeSent = false

  // What the listener threw, so that advance() can tell it from a throw of the engine or the transport.
  private var listenerThrew: Exception? = null
  private var netIn = ByteArray(0)
  private var netOut = ByteBuffer.allocate(engine.session.packetBufferSize)
  private var appIn = ByteBuffer.allocate(engine.session.applicationBufferSize)

  /** Why the session was refused, when this end knows (a certificate or the protocol check); null otherwise. */
  var failure: TlsFailure? = null
    private set

  fun open() {
    check(!started) { "already opened" }
    started = true
    deadline = clock.nowMillis() + config.handshakeTimeoutMs
    engine.beginHandshake()
    advance()
  }

  fun onBytes(bytes: ByteArray, offset: Int, length: Int) {
    if (ended) return
    check(started) { "open() first" }
    netIn += bytes.copyOfRange(offset, offset + length)
    advance()
  }

  /** The transport ended. */
  fun onTransportClosed() {
    if (ended) return
    end(if (secured) TlsEnd.TRUNCATED else TlsEnd.FAILED)
  }

  /** The protocol the engine negotiated, for tests. */
  internal fun protocolForTest(): String = engine.session.protocol

  fun tick() {
    if (!ended && !secured && started && clock.nowMillis() >= deadline) end(TlsEnd.TIMEOUT)
  }

  /** When [tick] next has something to do, or null once the handshake is done or the session over. */
  fun nextDeadline(): Long? = if (started && !secured && !ended) deadline else null

  /** Encrypts [bytes] and hands each record to the transport at once; throws if the session is not secure or is over. */
  override fun write(bytes: ByteArray) {
    check(secured) { "write before the handshake finished" }
    if (ended || closeSent) throw IOException("session closed")
    val src = ByteBuffer.wrap(bytes)
    while (src.hasRemaining()) {
      val r = wrap(src)
      if (r.status == SSLEngineResult.Status.CLOSED) throw IOException("session closed")
      check(r.bytesConsumed() > 0 || r.bytesProduced() > 0) { "TLS made no progress" }
    }
  }

  /**
   * Sends close_notify, then closes the transport. The transport is closed, and this session over, whatever the
   * close_notify throws, an `Error` too: that close is how the caller's side hears that the session ended. What
   * the transport's own close throws goes out. The listener is not called.
   */
  override fun close() {
    if (!ended && !closeSent) {
      closeSent = true
      try {
        engine.closeOutbound()
        seal(ByteBuffer.allocate(0))
      } catch (t: Throwable) {
        // the transport may already be gone, or memory with it; the close below is what matters
      }
    }
    ended = true
    raw.close()
  }

  private fun wrap(src: ByteBuffer): SSLEngineResult = seal(src).also { noteHandshake(it) }

  /** One wrap whose bytes go to the transport and nothing else: it neither makes the session secure nor calls the listener, so a session on its way out can use it. */
  private fun seal(src: ByteBuffer): SSLEngineResult {
    while (true) {
      netOut.clear()
      val r = engine.wrap(src, netOut)
      if (r.status == SSLEngineResult.Status.BUFFER_OVERFLOW) {
        netOut = ByteBuffer.allocate(maxOf(netOut.capacity() * 2, engine.session.packetBufferSize))
        continue
      }
      netOut.flip()
      if (netOut.hasRemaining()) {
        val out = ByteArray(netOut.remaining())
        netOut.get(out)
        raw.write(out)
      }
      return r
    }
  }

  /** Runs the handshake and unwraps what has arrived, until the engine needs more bytes. */
  private fun advance() {
    try {
      while (!ended) {
        when (engine.handshakeStatus) {
          SSLEngineResult.HandshakeStatus.NEED_TASK -> runTasks()
          SSLEngineResult.HandshakeStatus.NEED_WRAP -> wrap(ByteBuffer.allocate(0))
          else -> if (!unwrap()) return
        }
      }
    } catch (e: Exception) {
      if (e === listenerThrew) throw e
      sendAlert()
      if (!ended) end(if (secured && engine.useClientMode && !sawPlain) TlsEnd.REFUSED else TlsEnd.FAILED)
    }
  }

  /**
   * After a failure the engine may hold an alert for the peer, which learns why only if it is written before the
   * transport closes. Asked for whatever the engine's status is: Android's reports NOT_HANDSHAKING while it holds one.
   * An engine with nothing to say writes nothing.
   */
  private fun sendAlert() {
    try {
      if (!ended) seal(ByteBuffer.allocate(0))
    } catch (t: Throwable) {
      // the transport may be gone, or memory with it; the caller reports the failure that led here
    }
  }

  /** One unwrap of the buffered bytes; false when the engine needs more of them, or when the peer's close_notify ended the session. */
  private fun unwrap(): Boolean {
    if (netIn.isEmpty()) return false
    val src = ByteBuffer.wrap(netIn)
    appIn.clear()
    val r = engine.unwrap(src, appIn)
    netIn = netIn.copyOfRange(src.position(), netIn.size)
    when (r.status) {
      SSLEngineResult.Status.BUFFER_UNDERFLOW -> return false
      SSLEngineResult.Status.BUFFER_OVERFLOW -> {
        appIn = ByteBuffer.allocate(maxOf(appIn.capacity() * 2, engine.session.applicationBufferSize))
        return true
      }
      SSLEngineResult.Status.CLOSED -> {
        noteHandshake(r)
        if (!ended) {
          end(TlsEnd.CLEAN)
        }
        return false
      }
      else -> Unit
    }
    noteHandshake(r)
    if (r.bytesProduced() > 0 && !ended) {
      sawPlain = true
      val plain = ByteArray(r.bytesProduced())
      appIn.flip()
      appIn.get(plain)
      tell { onPlain(plain, 0, plain.size) }
    }
    return true
  }

  private fun runTasks() {
    while (true) (engine.delegatedTask ?: break).run()
  }

  private fun noteHandshake(r: SSLEngineResult) {
    if (secured || ended) return
    if (r.handshakeStatus != SSLEngineResult.HandshakeStatus.FINISHED) return
    if (engine.session.protocol != Tls.PROTOCOL) {
      failure = TlsFailure.PROTOCOL
      end(TlsEnd.FAILED)
      return
    }
    secured = true
    tell { onSecure() }
  }

  private fun end(how: TlsEnd) {
    if (ended) return
    ended = true
    if (failure == null) failure = trust.failure
    try {
      raw.close()
    } catch (e: Exception) {
      // best effort: the end is what is reported
    }
    tell { onEnd(how) }
  }

  private inline fun tell(call: TlsListener.() -> Unit) {
    try {
      listener.call()
    } catch (e: Exception) {
      listenerThrew = e
      throw e
    }
  }
}

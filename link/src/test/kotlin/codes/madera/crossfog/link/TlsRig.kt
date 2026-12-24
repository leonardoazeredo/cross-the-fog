package codes.madera.crossfog.link

import java.nio.ByteBuffer
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLEngineResult
import javax.net.ssl.SSLEngineResult.HandshakeStatus
import javax.net.ssl.SSLSession

/** A transport in memory: bytes written to one end are read at the other. */
class QueueStream : ByteStream {
  val queue = ArrayDeque<ByteArray>()
  var closed = false
  var writes = 0

  /** Runs ahead of each write: a throw stands in for one that failed. */
  var onWrite: () -> Unit = {}

  override fun write(bytes: ByteArray) {
    check(!closed) { "closed" }
    onWrite()
    writes++
    queue.addLast(bytes.copyOf())
  }

  override fun close() {
    closed = true
  }
}

/** What [Rig] needs of one end: the bytes it writes and the three things that can happen to it. */
interface RigSide {
  val out: QueueStream

  fun open()

  fun onBytes(bytes: ByteArray, offset: Int, length: Int)

  fun onTransportClosed()
}

/** A session made by [Sessions], with the transport it writes to. */
class BuiltSide(val session: SecureSession, override val out: QueueStream) : RigSide {
  override fun open() = session.open()

  override fun onBytes(bytes: ByteArray, offset: Int, length: Int) = session.onBytes(bytes, offset, length)

  override fun onTransportClosed() = session.onTransportClosed()
}

/** One end of a TLS session with the endpoint above it, as a caller would wire them. */
class Peer(
  identity: Identity,
  client: Boolean,
  val trust: PinningTrustManager,
  clock: Clock,
  config: LinkConfig,
  private val make: (ByteStream, LinkEvents) -> Endpoint,
  engine: SSLEngine = Tls.engine(identity, trust, client),
) : TlsListener, RigSide {
  override val out = QueueStream()
  val events = RecordingEvents()
  val session = TlsSession(out, engine, trust, clock, config, this)
  var endpoint: Endpoint? = null
  var secured = false
  val ends = mutableListOf<TlsEnd>()
  val end: TlsEnd? get() = ends.lastOrNull()
  var failureAtEnd: TlsFailure? = null
  var plainBytes = 0

  override fun open() = session.open()

  override fun onBytes(bytes: ByteArray, offset: Int, length: Int) = session.onBytes(bytes, offset, length)

  override fun onTransportClosed() = session.onTransportClosed()

  override fun onSecure() {
    secured = true
    endpoint = make(session, events).also { it.open() }
  }

  override fun onPlain(bytes: ByteArray, offset: Int, length: Int) {
    plainBytes += length
    endpoint?.onBytes(bytes, offset, length)
  }

  override fun onEnd(end: TlsEnd) {
    ends += end
    failureAtEnd = session.failure
    if (end == TlsEnd.CLEAN) endpoint?.onClosed() else endpoint?.closeWith(end.reason)
  }
}

/** How a [Rig] hands transport bytes to the other end. */
enum class Chunking { WHOLE, ONE_BYTE, JOINED, SEVEN_BYTES }

/** Two peers joined by memory, with a filter on each direction that a test can use to drop or change bytes. */
class Rig(val server: RigSide, val client: RigSide) {
  /** How transport bytes reach the other end: as written, a byte at a time, all queued bytes as one read, or in 7-byte reads. Always at a nonzero offset. */
  var chunking = Chunking.WHOLE

  /** False withholds the end of the transport, so an end must come from what was said inside TLS. */
  var deliverEof = true

  var toServer: (ByteArray) -> ByteArray? = { it }
  var toClient: (ByteArray) -> ByteArray? = { it }
  private var serverEof = false
  private var clientEof = false

  private var cutting = false

  /** Drops what is in flight and ends both transports without a close_notify, as a lost connection does. */
  fun cut() {
    cutting = true
  }

  /** Opens both ends (unless [open] is false), then moves bytes until nothing is left to move. */
  fun run(open: Boolean = true, rounds: Int = 500) {
    if (open) {
      server.open()
      client.open()
    }
    settle(rounds)
  }

  private fun drain(queue: ArrayDeque<ByteArray>, filter: (ByteArray) -> ByteArray?): List<ByteArray> {
    val kept = mutableListOf<ByteArray>()
    while (queue.isNotEmpty()) filter(queue.removeFirst())?.let { kept += it }
    return when (chunking) {
      Chunking.WHOLE -> kept
      Chunking.JOINED -> if (kept.isEmpty()) emptyList() else listOf(kept.fold(ByteArray(0)) { a, b -> a + b })
      Chunking.ONE_BYTE -> kept.flatMap { c -> c.map { byteArrayOf(it) } }
      // all queued bytes cut into pieces that start and end partway into a record
      Chunking.SEVEN_BYTES -> kept.fold(ByteArray(0)) { a, b -> a + b }.toList().chunked(7).map { it.toByteArray() }
    }
  }

  private fun push(to: RigSide, bytes: ByteArray) {
    val padded = ByteArray(bytes.size + 3)
    System.arraycopy(bytes, 0, padded, 3, bytes.size)
    to.onBytes(padded, 3, bytes.size)
  }

  fun settle(rounds: Int = 500) {
    repeat(rounds) {
      if (cutting) {
        cutting = false
        client.out.queue.clear()
        server.out.queue.clear()
        server.onTransportClosed()
        client.onTransportClosed()
        return
      }
      var moved = false
      for (chunk in drain(client.out.queue, toServer)) {
        moved = true
        if (!cutting) push(server, chunk)
      }
      for (chunk in drain(server.out.queue, toClient)) {
        moved = true
        if (!cutting) push(client, chunk)
      }
      if (deliverEof && !cutting && client.out.closed && client.out.queue.isEmpty() && !serverEof) {
        serverEof = true
        moved = true
        server.onTransportClosed()
      }
      if (deliverEof && !cutting && server.out.closed && server.out.queue.isEmpty() && !clientEof) {
        clientEof = true
        moved = true
        client.onTransportClosed()
      }
      if (!moved && !cutting) return
    }
    error("did not settle")
  }
}

/** An engine for the given role that offers only [protocols] (TLS 1.2 by default), over the same identity and trust, to show a peer that offers less is refused. */
fun tls12Engine(identity: Identity, trust: PinningTrustManager, client: Boolean, protocols: Array<String> = arrayOf("TLSv1.2")): SSLEngine {
  val context = SSLContext.getInstance("TLS")
  val keys = javax.net.ssl.KeyManagerFactory.getInstance("SunX509")
  val store = java.security.KeyStore.getInstance("PKCS12").apply { load(null, null) }
  store.setKeyEntry("k", identity.key, charArrayOf(), identity.chain.toTypedArray())
  keys.init(store, charArrayOf())
  context.init(keys.keyManagers, arrayOf(trust), null)
  return context.createSSLEngine().apply {
    useClientMode = client
    enabledProtocols = protocols
    if (!client) needClientAuth = true
  }
}

/**
 * [inner] with two things only another engine or peer would show:
 *
 * - it refuses a certificate as Android's does, inside `unwrap`, and then holds the alert but reports
 *   [HandshakeStatus.NOT_HANDSHAKING] (the JVM's refuses in a task and asks for a wrap).
 *   With the alert it says FINISHED, the worst an engine could do: an alert must never make a session secure;
 * - it asks for one wrap, and has a record for it, when [asksForWrap] is set, as an engine does that answers a peer's key update.
 */
class StandInEngine(private val inner: SSLEngine, private val trust: PinningTrustManager) : SSLEngine() {
  var asksForWrap = false

  override fun getHandshakeStatus(): HandshakeStatus = when {
    trust.failure != null -> HandshakeStatus.NOT_HANDSHAKING
    asksForWrap -> HandshakeStatus.NEED_WRAP
    else -> inner.handshakeStatus
  }

  override fun unwrap(src: ByteBuffer, dsts: Array<out ByteBuffer>, offset: Int, length: Int): SSLEngineResult {
    val r = inner.unwrap(src, dsts, offset, length)
    while (true) (inner.delegatedTask ?: break).run()
    // The JVM's throws what a task met at the next call.
    if (trust.failure != null) return inner.unwrap(ByteBuffer.allocate(0), dsts, offset, length)
    // FINISHED is said once, in a result.
    val status = if (r.handshakeStatus == HandshakeStatus.NEED_TASK) inner.handshakeStatus else r.handshakeStatus
    return SSLEngineResult(r.status, status, r.bytesConsumed(), r.bytesProduced())
  }

  override fun getDelegatedTask(): Runnable? = null
  override fun wrap(srcs: Array<out ByteBuffer>, offset: Int, length: Int, dst: ByteBuffer): SSLEngineResult {
    if (trust.failure != null) {
      val r = inner.wrap(srcs, offset, length, dst)
      return SSLEngineResult(r.status, HandshakeStatus.FINISHED, r.bytesConsumed(), r.bytesProduced())
    }
    if (!asksForWrap) return inner.wrap(srcs, offset, length, dst)
    asksForWrap = false
    return inner.wrap(ByteBuffer.wrap(byteArrayOf(0)), dst)
  }

  override fun closeInbound() = inner.closeInbound()
  override fun isInboundDone() = inner.isInboundDone
  override fun closeOutbound() = inner.closeOutbound()
  override fun isOutboundDone() = inner.isOutboundDone
  override fun getSupportedCipherSuites(): Array<String> = inner.supportedCipherSuites
  override fun getEnabledCipherSuites(): Array<String> = inner.enabledCipherSuites
  override fun setEnabledCipherSuites(suites: Array<out String>) = inner.setEnabledCipherSuites(suites)
  override fun getSupportedProtocols(): Array<String> = inner.supportedProtocols
  override fun getEnabledProtocols(): Array<String> = inner.enabledProtocols
  override fun setEnabledProtocols(protocols: Array<out String>) = inner.setEnabledProtocols(protocols)
  override fun getSession(): SSLSession = inner.session
  override fun beginHandshake() = inner.beginHandshake()
  override fun setUseClientMode(mode: Boolean) = inner.setUseClientMode(mode)
  override fun getUseClientMode() = inner.useClientMode
  override fun setNeedClientAuth(need: Boolean) = inner.setNeedClientAuth(need)
  override fun getNeedClientAuth() = inner.needClientAuth
  override fun setWantClientAuth(want: Boolean) = inner.setWantClientAuth(want)
  override fun getWantClientAuth() = inner.wantClientAuth
  override fun setEnableSessionCreation(flag: Boolean) = inner.setEnableSessionCreation(flag)
  override fun getEnableSessionCreation() = inner.enableSessionCreation
}

/** The normal session: the phone is the TLS server, the watch the TLS client. */
class NormalRig(
  val phoneId: Identity = TestKeys.phone,
  val watchId: Identity = TestKeys.watch,
  val phonePins: PinStore = MemoryPins(TestKeys.watch.spkiHash()),
  val watchPins: PinStore = MemoryPins(TestKeys.phone.spkiHash()),
  val clock: FakeClock = FakeClock(),
  val config: LinkConfig = LinkConfig(),
  phoneEngine: (PinningTrustManager) -> SSLEngine = { Tls.engine(phoneId, it, client = false) },
) {
  val phoneRoutes = FakePhoneRoutes()
  val sink = FakeSink()
  val watchRoutes = FakeWatchRoutes()
  val outbox = FakeOutbox()
  private val phoneTrust = PinningTrustManager.pinned(phonePins)
  val phone = Peer(phoneId, false, phoneTrust, clock, config, { s, e -> PhoneEndpoint(s, clock, phoneRoutes, sink, e, config) }, phoneEngine(phoneTrust))
  val watch = Peer(watchId, true, PinningTrustManager.pinned(watchPins), clock, config, { s, e -> WatchEndpoint(s, clock, watchRoutes, outbox, e, config) })
  val rig = Rig(phone, watch)
}

/** The pairing session: the watch is the TLS server and shows the QR, the phone the TLS client. */
class PairRig(
  val clock: FakeClock = FakeClock(),
  val config: LinkConfig = LinkConfig(),
  val offer: PairingOffer = PairingOffer(clock, config),
  val watchId: Identity = TestKeys.watch,
  val phoneId: Identity = TestKeys.phone,
  val watchPins: PinStore = MemoryPins(),
  val phonePins: PinStore = MemoryPins(),
  val qr: QrPayload = offer.payload(watchId.spkiHash(), "tcp:192.168.1.5:4242"),
  phoneTrustExpects: ByteArray = qr.watchHash,
  /** Cut the connection right after the watch (true) or the phone (false) wrote the message of this class name. */
  private val cutAfter: Pair<Boolean, String>? = null,
) {
  private fun tap(stream: ByteStream, watchSide: Boolean): ByteStream =
    if (cutAfter != null && cutAfter.first == watchSide) Tap(stream, cutAfter.second) { rig.cut() } else stream

  private val watchTrust = PinningTrustManager.acceptingAnyKey()
  val watch = Peer(watchId, false, watchTrust, clock, config, { s, e ->
    WatchPairingEndpoint(tap(s, true), clock, e, config, offer, watchId.spkiHash(), { watchTrust.peerHash }, watchPins)
  })
  lateinit var phoneEndpoint: PhonePairingEndpoint
  val phone = Peer(phoneId, true, PinningTrustManager.expecting(phoneTrustExpects), clock, config, { s, e ->
    PhonePairingEndpoint(tap(s, false), clock, e, config, qr, phoneId.spkiHash(), phonePins).also { phoneEndpoint = it }
  })
  val rig = Rig(watch, phone)
}

/** Passes writes through and calls [onSent] after the frame of the message named [type] has been written. */
class Tap(private val inner: ByteStream, private val type: String, private val onSent: () -> Unit) : ByteStream {
  private var expecting = true

  override fun write(bytes: ByteArray) {
    inner.write(bytes)
    if (expecting) {
      expecting = false
      return
    }
    expecting = true
    if (Messages.parse(bytes)::class.simpleName == type) onSent()
  }

  override fun close() = inner.close()
}

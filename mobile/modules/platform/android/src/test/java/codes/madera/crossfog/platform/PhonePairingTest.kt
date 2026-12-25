package codes.madera.crossfog.platform

import codes.madera.crossfog.link.CloseReason
import codes.madera.crossfog.link.LinkConfig
import codes.madera.crossfog.link.QrPayload
import codes.madera.crossfog.link.SessionDriver
import codes.madera.crossfog.link.Sessions
import codes.madera.crossfog.link.spkiHash
import java.io.File
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.security.KeyStoreException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** The phone's pairing against a real watch end over loopback. [after] checks every way out for what it may leave. */
class PhonePairingTest {
  @get:Rule val tmp: TemporaryFolder = TemporaryFolder()

  private val watchHash = PairingKeys.watch.spkiHash()
  private val oldPin = ByteArray(32) { 9 }
  private val opened = mutableListOf<AutoCloseable>()
  private lateinit var phone: PhoneEnd

  @Before
  fun before() {
    phone = PhoneEnd(tmp.newFolder())
  }

  private fun <T : AutoCloseable> opened(it: T) = it.also(opened::add)

  private fun watch() = opened(PairingWatch())

  /** With an old pairing there, so each test shows what becomes of it. */
  private fun withOldPin() = phone.pins.put(oldPin)

  private fun assertOldPinStays() {
    assertArrayEquals(oldPin, phone.pins.get())
    assertEquals("what this phone stores did not change, so nothing is said", emptyList<Boolean>(), phone.events.toList())
  }

  @After
  fun after() {
    phone.pairsAgain()
    opened.forEach { it.close() }
    phone.close()
  }

  // How a pairing can end.

  @Test
  fun aPairingStoresTheWatchesKeyAndThePageHearsPaired() {
    val watch = watch()
    assertNull(phone.outcomeOf(watch.qr))
    assertArrayEquals(watchHash, phone.pins.get())
    assertArrayEquals(PairingKeys.phone.spkiHash(), watch.pin)
    assertEquals("the page hears the status before the call returns", listOf("load", "connect", "emit true", "report"), phone.steps.toList())
  }

  @Test
  fun aPairingReplacesTheOldPin() {
    withOldPin()
    assertNull(phone.outcomeOf(watch().qr))
    assertArrayEquals(watchHash, phone.pins.get())
    assertEquals(listOf(true), phone.events.toList())
  }

  @Test
  fun aCodeTheWatchDoesNotTakeIsRefused() {
    withOldPin()
    val watch = watch()
    val wrong = Listener.qr(watchHash, ByteArray(16) { 1 }, watch.port)
    assertEquals(PairFailureKind.REFUSED, phone.outcomeOf(wrong))
    assertOldPinStays()
    watch.clock.ahead = PATIENT.session.pairingWindowMs
    assertEquals("expired", PairFailureKind.REFUSED, phone.outcomeOf(watch.qr))
    assertOldPinStays()
  }

  @Test
  fun aUsedCodeIsRefusedAndThePairingItMadeStays() {
    val watch = watch()
    assertNull(phone.outcomeOf(watch.qr))
    assertEquals(PairFailureKind.REFUSED, phone.outcomeOf(watch.qr))
    assertArrayEquals(watchHash, phone.pins.get())
    assertEquals(listOf(true), phone.events.toList())
  }

  @Test
  fun aWatchWithAnotherKeyIsTheWrongWatch() {
    withOldPin()
    val watch = watch()
    assertEquals(PairFailureKind.WRONG_WATCH, phone.outcomeOf(Listener.qr(ByteArray(32) { 3 }, ByteArray(16), watch.port)))
    assertOldPinStays()
    assertNull(watch.pin)
  }

  @Test
  fun aWatchThatIsNotThereIsUnreachable() {
    withOldPin()
    val port = Listener {}.use { it.port }
    assertEquals(PairFailureKind.UNREACHABLE, phone.outcomeOf(Listener.qr(watchHash, ByteArray(16), port)))
    phone.onConnect = { throw SocketTimeoutException("no answer from 127.0.0.1") }
    assertEquals(PairFailureKind.UNREACHABLE, phone.outcomeOf(Listener.qr(watchHash, ByteArray(16), port)))
    assertOldPinStays()
  }

  @Test
  fun aWatchThatSaysNothingRunsOutOfTime() {
    phone = PhoneEnd(tmp.newFolder(), PairingLimits(session = LinkConfig(handshakeTimeoutMs = 50)))
    withOldPin()
    assertEquals(PairFailureKind.TIMEOUT, phone.outcomeOf(silent().qr))
    assertOldPinStays()
    // The limit is for the silent watch only: the call after it needs time for a real handshake.
    phone.close()
    phone = PhoneEnd(tmp.newFolder())
  }

  @Test
  fun aWatchThatFallsSilentAfterTheHandshakeRunsOutOfTimeToo() {
    withOldPin()
    val watch = watch()
    val storing = CountDownLatch(1)
    val go = CountDownLatch(1)
    watch.beforeStore = {
      storing.countDown()
      go.within("the phone's limit")
    }
    val call = phone.call(watch.qr)
    // The watch stores only after the handshake and the proof of the code.
    storing.within("the watch's store")
    eventually("the end of the session") {
      // Not once the session has ended: that would use up the driver's limit for the close.
      phone.reasons.isNotEmpty().also { ended ->
        if (!ended) {
          phone.clock.ahead += PATIENT.session.confirmTimeoutMs
          // Has the driver look at the clock again.
          phone.drivers.single().wake()
        }
      }
    }
    go.countDown()
    assertEquals(PairFailureKind.TIMEOUT, call.outcome())
    assertEquals(listOf(CloseReason.TIMEOUT), phone.reasons.toList())
    assertOldPinStays()
  }

  @Test
  fun theConnectGetsItsLimit() {
    phone = PhoneEnd(tmp.newFolder(), PairingLimits(connectTimeoutMs = 34_567, session = PATIENT.session))
    assertNull(phone.outcomeOf(watch().qr))
    assertEquals(listOf(34_567), phone.connects.map { it.second })
  }

  /** The numbers are guesses; what they are for is not. */
  @Test
  fun theLimitsAreShorterThanAWalksAndEndWithinAMinute() {
    val limits = PairingLimits()
    val walk = LinkConfig()
    assertTrue("the close", limits.session.closeTimeoutMs < walk.closeTimeoutMs)
    assertTrue("an answer", limits.session.confirmTimeoutMs < walk.confirmTimeoutMs)
    val steps = with(limits.session) { handshakeTimeoutMs + helloTimeoutMs + 2 * confirmTimeoutMs + closeTimeoutMs }
    assertTrue("a user is watching", limits.connectTimeoutMs in 1..60_000 && limits.connectTimeoutMs + steps <= 60_000)
  }

  /** 203.0.113.0/24 is kept for examples; the hook lets nothing out. */
  @Test
  fun anyAddressAndPortInRangeIsAskedForAsItIsWritten() {
    phone.onConnect = { throw IOException("goes nowhere") }
    val code = QrPayload(watchHash, ByteArray(16), "tcp:203.0.113.255:65535").encode()
    assertEquals(PairFailureKind.UNREACHABLE, phone.outcomeOf(code))
    val address = phone.connects.single().first as InetSocketAddress
    assertArrayEquals(byteArrayOf(203.toByte(), 0, 113, 255.toByte()), address.address.address)
    assertEquals(65_535, address.port)
  }

  @Test
  fun aWatchThatHangsUpIsAFailure() {
    withOldPin()
    val listener = opened(Listener { it.close() })
    assertEquals(PairFailureKind.FAILED, phone.outcomeOf(Listener.qr(watchHash, ByteArray(16), listener.port)))
    assertOldPinStays()
  }

  /** One refusal is no proof that the pairing is gone. */
  @Test
  fun aTlsRefusalIsAFailureAndClearsNothing() {
    withOldPin()
    // A TLS server that trusts another phone.
    val clock = TestClock()
    val listener = opened(Listener { socket ->
      val ended = CountDownLatch(1)
      SessionDriver(
        socket.getInputStream(), socket.getOutputStream(), socket::shutdownOutput, socket::close,
        clock, PATIENT.session, {}, ended::countDown,
      ) { raw ->
        val link = PhoneLinkStandIn(PairingKeys.other.spkiHash())
        Sessions.normalPhone(raw, PairingKeys.watch, link, link, link, clock, PATIENT.session, PairingWatch.Quiet)
      }.start()
      ended.await(WAIT_S, TimeUnit.SECONDS)
    })
    assertEquals(PairFailureKind.FAILED, phone.outcomeOf(Listener.qr(watchHash, ByteArray(16), listener.port)))
    assertEquals(listOf(CloseReason.TLS_REFUSED), phone.reasons.toList())
    assertOldPinStays()
  }

  // What cannot start.

  @Test
  fun aCodeThatCannotBeUsedIsRefusedWithNoKeyAndNoConnect() {
    withOldPin()
    fun qr(hint: String) = QrPayload(watchHash, ByteArray(16), hint).encode()
    for (hint in listOf("tcp:999.1.1.1:80", "tcp:127.0.0.256:80", "tcp:127.0.0.1:0", "tcp:127.0.0.1:65536", "tcp:127.0.0.1:99999")) {
      assertEquals(hint, PairFailureKind.INVALID_QR, phone.outcomeOf(qr(hint)))
    }
    assertEquals(PairFailureKind.INVALID_QR, phone.outcomeOf("no code at all"))
    assertEquals(PairFailureKind.NO_TRANSPORT, phone.outcomeOf(qr("rfcomm")))
    assertEquals(List(7) { "report" }, phone.steps.toList())
    assertEquals(0, phone.sockets.size)
    assertOldPinStays()
  }

  @Test
  fun aPairingThatCannotStartClosesItsSocketAndFails() {
    withOldPin()
    val watch = watch()
    phone.onKey = { throw KeyStoreException("busy") }
    assertEquals("no key", PairFailureKind.FAILED, phone.outcomeOf(watch.qr))
    assertEquals(0, phone.sockets.size)
    phone.onKey = { throw OutOfMemoryError() }
    assertEquals("an Error", PairFailureKind.FAILED, phone.outcomeOf(watch.qr))
    phone.onKey = {}
    phone.onStreams = { throw IOException("no stream") }
    assertEquals("no streams", PairFailureKind.FAILED, phone.outcomeOf(watch.qr))
    phone.onStreams = {}
    phone.onStart = { throw OutOfMemoryError() }
    assertEquals("no driver", PairFailureKind.FAILED, phone.outcomeOf(watch.qr))
    assertEquals(listOf(true, true), phone.sockets.map { it.isClosed })
    assertOldPinStays()
  }

  @Test
  fun aSessionThatCannotBeMadeIsAFailure() {
    withOldPin()
    phone.newSession = { _, _, _, _, _, _, _ -> throw IllegalStateException("no TLS") }
    assertEquals(PairFailureKind.FAILED, phone.outcomeOf(watch().qr))
    assertOldPinStays()
  }

  // One at a time.

  @Test
  fun aSecondCallWhileOneRunsIsBusyAndDoesNotDisturbIt() {
    val watch = watch()
    val connecting = CountDownLatch(1)
    val go = CountDownLatch(1)
    phone.onConnect = {
      connecting.countDown()
      go.within("the connect's turn")
      it()
    }
    val first = phone.call(watch.qr)
    connecting.within("the connect")
    assertEquals(PairFailureKind.BUSY, phone.outcomeOf(watch.qr))
    assertFalse(first.isOver)
    go.countDown()
    assertNull(first.outcome())
    assertEquals(1, phone.sockets.size)
  }

  @Test
  fun thePairingIsBusyUntilTheDriverHasEnded() {
    val watch = watch()
    val closing = CountDownLatch(1)
    val go = CountDownLatch(1)
    phone.onCloseSocket = {
      closing.countDown()
      go.within("the close's turn")
    }
    val first = phone.call(watch.qr)
    closing.within("the end of the session")
    assertArrayEquals("the pin is stored", watchHash, phone.pins.get())
    assertFalse("reported before the driver's end", first.isOver)
    assertEquals(PairFailureKind.BUSY, phone.outcomeOf(watch.qr))
    go.countDown()
    assertNull(first.outcome())
  }

  // Cancel.

  @Test
  fun aCancelWhenNothingRunsDoesNothing() {
    withOldPin()
    phone.pairing.cancel()
    assertOldPinStays()
  }

  @Test
  fun aCancelBeforeTheConnectConnectsNothing() {
    withOldPin()
    phone.onKey = { phone.pairing.cancel() }
    assertEquals(PairFailureKind.CANCELLED, phone.outcomeOf(watch().qr))
    assertFalse("connect" in phone.steps)
    assertOldPinStays()
  }

  @Test
  fun aCancelEndsAConnectThatHangs() {
    withOldPin()
    val connecting = CountDownLatch(1)
    val closed = CountDownLatch(1)
    phone.onCloseSocket = { closed.countDown() }
    phone.onConnect = {
      connecting.countDown()
      closed.within("the close of the socket")
      throw IOException("closed under the connect to 127.0.0.1")
    }
    val call = phone.call(watch().qr)
    connecting.within("the connect")
    phone.pairing.cancel()
    assertEquals("the cancel did not close the socket", 0L, closed.count)
    assertEquals(PairFailureKind.CANCELLED, call.outcome())
    assertEquals("the failure this end made is not logged", emptyList<String>(), phone.logged.toList())
    assertOldPinStays()
  }

  @Test
  fun aCancelBetweenTheConnectAndTheStartStartsNothing() {
    withOldPin()
    var started = false
    phone.onConnect = {
      it()
      phone.pairing.cancel()
    }
    phone.onStart = {
      started = true
      it()
    }
    // The socket is closed by the cancel, so what fails next is a look at a closed socket: still a cancel.
    assertEquals(PairFailureKind.CANCELLED, phone.outcomeOf(watch().qr))
    assertFalse(started)
    assertOldPinStays()
  }

  /** The cancel's close of the socket fails, so the streams still open and only the look at the outcome stops the start. */
  @Test
  fun aCancelWhileTheStreamsAreOpenedStartsNothing() {
    withOldPin()
    var started = false
    phone.onStreams = {
      phone.onStreams = {}
      phone.onCloseSocket = { throw IOException("cannot close") }
      phone.pairing.cancel()
      phone.onCloseSocket = {}
    }
    phone.onStart = {
      started = true
      it()
    }
    assertEquals(PairFailureKind.CANCELLED, phone.outcomeOf(watch().qr))
    assertFalse(started)
    assertOldPinStays()
  }

  @Test
  fun aCancelAsTheDriverStartsEndsTheSession() {
    withOldPin()
    val watch = watch()
    phone.onStart = {
      phone.pairing.cancel()
      it()
    }
    assertEquals(PairFailureKind.CANCELLED, phone.outcomeOf(watch.qr))
    assertNull(watch.pin)
    assertOldPinStays()
  }

  @Test
  fun aCancelDuringTheHandshakeEndsIt() {
    withOldPin()
    val silent = silent()
    val call = phone.call(silent.qr)
    silent.spoken.within("the phone's first bytes")
    phone.pairing.cancel()
    assertEquals(PairFailureKind.CANCELLED, call.outcome())
    assertOldPinStays()
  }

  @Test
  fun aCancelJustBeforeTheStoreStoresNothing() {
    withOldPin()
    val watch = watch()
    val go = CountDownLatch(1)
    val storing = CountDownLatch(1)
    watch.beforeStore = {
      storing.countDown()
      go.within("the watch's turn")
    }
    val call = phone.call(watch.qr)
    storing.within("the watch's store")
    phone.justBeforeTheStore(go) { phone.pairing.cancel() }
    assertEquals(PairFailureKind.CANCELLED, call.outcome())
    assertEquals("the session must not think it paired", listOf(CloseReason.STORE_FAILED), phone.reasons.toList())
    assertOldPinStays()
    assertArrayEquals("the watch holds this phone's key all the same", PairingKeys.phone.spkiHash(), watch.pin)
  }

  /** Runs [act] after the store's write and before the attempt hears of the session's end. */
  private fun betweenTheWriteAndTheSessionsEnd(act: () -> Unit) {
    phone.onSessionEnd = {
      phone.onSessionEnd = {}
      // Not on the session's own thread: neither call comes from there.
      val acting = thread(block = act)
      acting.join(TimeUnit.SECONDS.toMillis(WAIT_S))
      assertFalse("waits for the session", acting.isAlive)
    }
  }

  @Test
  fun aCancelAfterTheStoreComesTooLate() {
    withOldPin()
    betweenTheWriteAndTheSessionsEnd { phone.pairing.cancel() }
    assertNull(phone.outcomeOf(watch().qr))
    assertArrayEquals(watchHash, phone.pins.get())
    assertEquals(listOf(true), phone.events.toList())
  }

  @Test
  fun aCancelAfterAWriteThatFailedOnceThePinWasThereReportsTheFailure() {
    withOldPin()
    phone.onPut = {
      it()
      throw IOException("cannot sync")
    }
    betweenTheWriteAndTheSessionsEnd { phone.pairing.cancel() }
    assertEquals(PairFailureKind.FAILED, phone.outcomeOf(watch().qr))
    assertArrayEquals(watchHash, phone.pins.get())
    assertEquals(listOf(true), phone.events.toList())
  }

  @Test
  fun aCancelAfterAWriteThatStoredNothingReportsTheFailureAndTheOldPinStays() {
    withOldPin()
    phone.onPut = { throw IOException("disk full") }
    betweenTheWriteAndTheSessionsEnd { phone.pairing.cancel() }
    assertEquals(PairFailureKind.FAILED, phone.outcomeOf(watch().qr))
    assertArrayEquals(oldPin, phone.pins.get())
    assertEquals(listOf(true), phone.events.toList())
  }

  @Test
  fun anUnpairAfterAWriteThatFailedStillWins() {
    for (written in listOf(true, false)) {
      withOldPin()
      phone.onPut = {
        if (written) it()
        throw IOException("cannot store")
      }
      betweenTheWriteAndTheSessionsEnd { phone.state.unpair() }
      assertEquals(PairFailureKind.CANCELLED, phone.outcomeOf(watch().qr))
      assertNull(phone.pins.get())
      assertFalse(phone.events.last())
      phone.onPut = { it() }
    }
  }

  @Test
  fun aCancelAfterTheSessionsEndStillReportsPaired() {
    val call = heldAtItsEnd { phone.pairing.cancel() }
    assertNull(call.outcome())
    assertArrayEquals(watchHash, phone.pins.get())
    phone.pairing.cancel()
    assertArrayEquals(watchHash, phone.pins.get())
    assertEquals(listOf(true), phone.events.toList())
  }

  /** The first to decide wins, a failure too. */
  @Test
  fun aCancelAfterTheSessionFailedReportsTheFailure() {
    val watch = watch()
    val call = heldAtItsEnd(Listener.qr(watchHash, ByteArray(16) { 1 }, watch.port)) { phone.pairing.cancel() }
    assertEquals(PairFailureKind.REFUSED, call.outcome())
  }

  // Unpair.

  @Test
  fun anUnpairWhileThePinIsBeingStoredLeavesNone() {
    val watch = watch()
    var unpair: Thread? = null
    phone.onPut = {
      it()
      unpair = thread { phone.state.unpair() }
      phone.awaitQueued()
    }
    assertEquals(PairFailureKind.CANCELLED, phone.outcomeOf(watch.qr))
    unpair!!.join()
    assertNull(phone.pins.get())
    assertFalse(phone.events.last())
  }

  @Test
  fun anUnpairJustBeforeTheStoreLetsNoPinIn() {
    withOldPin()
    val watch = watch()
    val go = CountDownLatch(1)
    val storing = CountDownLatch(1)
    watch.beforeStore = {
      storing.countDown()
      go.within("the watch's turn")
    }
    val call = phone.call(watch.qr)
    storing.within("the watch's store")
    // The pairing's own unpair: the state's would emit, and this thread holds the lock.
    phone.justBeforeTheStore(go) { phone.pairing.unpair() }
    assertEquals(PairFailureKind.CANCELLED, call.outcome())
    assertEquals("the session must not think it paired", listOf(CloseReason.STORE_FAILED), phone.reasons.toList())
    assertNull(phone.pins.get())
  }

  @Test
  fun anUnpairBetweenTheStoreAndTheDriversEndIsACancel() {
    val call = heldAtItsEnd {
      assertArrayEquals(watchHash, phone.pins.get())
      phone.state.unpair()
    }
    assertEquals(PairFailureKind.CANCELLED, call.outcome())
    assertNull(phone.pins.get())
    assertEquals(listOf(false, false), phone.events.toList())
  }

  /** In between, the session could store its pin after the clear. */
  @Test
  fun anUnpairClearsInOneStepWithTheEndOfTheAttempt() {
    withOldPin()
    var held = false
    phone.onClear = {
      held = phone.pairing.lock.isHeldByCurrentThread
      it()
    }
    phone.state.unpair()
    assertTrue(held)
  }

  @Test
  fun anUnpairEndsTheConnectAndTheHandshake() {
    withOldPin()
    phone.onConnect = {
      it()
      phone.state.unpair()
    }
    assertEquals(PairFailureKind.CANCELLED, phone.outcomeOf(watch().qr))
    assertNull(phone.pins.get())
    phone.onConnect = { it() }
    val silent = silent()
    val call = phone.call(silent.qr)
    silent.spoken.within("the phone's first bytes")
    phone.state.unpair()
    assertEquals(PairFailureKind.CANCELLED, call.outcome())
    assertEquals(listOf(false, false), phone.events.toList())
  }

  @Test
  fun anUnpairWhoseClearFailsStillEndsThePairing() {
    withOldPin()
    val silent = silent()
    val call = phone.call(silent.qr)
    silent.spoken.within("the phone's first bytes")
    phone.onClear = { throw IOException("cannot delete the pin") }
    assertTrue(runCatching { phone.state.unpair() }.exceptionOrNull() is IOException)
    assertEquals(PairFailureKind.CANCELLED, call.outcome())
    assertArrayEquals(oldPin, phone.pins.get())
    assertEquals("the page hears what is stored", listOf(true), phone.events.toList())
  }

  // The status the page hears.

  @Test
  fun aStoreThatFailsAfterItsRenameIsAFailureAndThePageHearsWhatIsStored() {
    phone.onPut = {
      it()
      throw IOException("cannot sync")
    }
    assertEquals(PairFailureKind.FAILED, phone.outcomeOf(watch().qr))
    assertArrayEquals(watchHash, phone.pins.get())
    assertEquals(listOf(true), phone.events.toList())
  }

  @Test
  fun aStoreThatFailsBeforeItsRenameKeepsTheOldPin() {
    withOldPin()
    phone.onPut = { throw IOException("disk full") }
    assertEquals(PairFailureKind.FAILED, phone.outcomeOf(watch().qr))
    assertArrayEquals(oldPin, phone.pins.get())
    assertEquals(listOf(true), phone.events.toList())
  }

  /** Android's sync throws an `ErrnoException`, which is no `IOException`. */
  private class NoIOException : Exception("a path")

  @Test
  fun aFailedSyncOfAnyClassIsAFailureAndThePageHearsWhatIsStored() {
    phone.onSync = { throw NoIOException() }
    assertEquals("the folder's own sync comes before the write", PairFailureKind.FAILED, phone.outcomeOf(watch().qr))
    assertNull(phone.pins.get())
    phone.onSync = {}
    withOldPin()
    phone.onSync = { throw NoIOException() }
    assertEquals("this one comes after the rename", PairFailureKind.FAILED, phone.outcomeOf(watch().qr))
    assertArrayEquals(watchHash, phone.pins.get())
    assertEquals(listOf(false, true), phone.events.toList())
    assertEquals(listOf(CloseReason.STORE_FAILED, CloseReason.STORE_FAILED), phone.reasons.toList())
  }

  @Test
  fun aFailedSyncOfAStaleClearEndsThePairingBeforeAKeyIsMade() {
    withOldPin()
    phone.hasKey = false
    phone.onSync = { throw NoIOException() }
    assertEquals(PairFailureKind.FAILED, phone.outcomeOf(watch().qr))
    assertNull("the pin went before the sync", phone.pins.get())
    assertEquals(listOf("emit false", "report"), phone.steps.toList())
  }

  @Test
  fun anUnpairInsideTheEventMakesTheLastOneTrue() {
    phone.onEmit = { paired ->
      phone.onEmit = {}
      // Another thread's unpair, whose own event comes before this one is delivered.
      if (paired) thread { phone.state.unpair() }.join()
    }
    assertNull(phone.outcomeOf(watch().qr))
    assertNull(phone.pins.get())
    assertEquals("the unpair's, then this one's second look", listOf(true, false, false), phone.events.toList())
  }

  @Test
  fun aPageThatCannotBeToldStillGetsItsAnswer() {
    phone.onEmit = { throw IllegalStateException("torn down") }
    assertNull(phone.outcomeOf(watch().qr))
    assertArrayEquals(watchHash, phone.pins.get())
  }

  // A lost key.

  @Test
  fun anOldPinWithoutItsKeyIsClearedAndAnnouncedBeforeANewKeyIsMade() {
    withOldPin()
    phone.hasKey = false
    val port = Listener {}.use { it.port }
    assertEquals(PairFailureKind.UNREACHABLE, phone.outcomeOf(Listener.qr(watchHash, ByteArray(16), port)))
    assertNull(phone.pins.get())
    assertEquals(listOf("emit false", "make", "connect", "report"), phone.steps.toList())
    assertFalse(phone.state.status().paired)
  }

  @Test
  fun aFirstPairingHasNoStalePinToAnnounce() {
    phone.hasKey = false
    assertNull(phone.outcomeOf(watch().qr))
    assertEquals(listOf(true), phone.events.toList())
  }

  @Test
  fun aKeystoreThatCannotAnswerEndsThePairingBeforeAKeyIsMade() {
    withOldPin()
    phone.onAskKey = { throw KeyStoreException("busy") }
    assertEquals(PairFailureKind.FAILED, phone.outcomeOf(watch().qr))
    assertEquals(listOf("report"), phone.steps.toList())
    assertOldPinStays()
  }

  @Test
  fun aFirstPairingMakesItsKeyOnlyAfterItWasSaidToBeAbsent() {
    phone.hasKey = false
    assertNull(phone.outcomeOf(watch().qr))
    assertEquals(listOf("make", "connect", "emit true", "report"), phone.steps.toList())
  }

  @Test
  fun aKeyThatIsThereButDoesNotLoadIsNotReplacedBesideAPin() {
    withOldPin()
    phone.onLoad = { throw IllegalStateException("the link identity has no certificate") }
    assertEquals(PairFailureKind.FAILED, phone.outcomeOf(watch().qr))
    assertEquals("neither made nor connected", listOf("load", "report"), phone.steps.toList())
    assertOldPinStays()
  }

  @Test
  fun aKeyThatDoesNotLoadIsReplacedWithNoPinStored() {
    phone.onLoad = { throw IllegalStateException("the link identity has no certificate") }
    assertNull(phone.outcomeOf(watch().qr))
    assertEquals(listOf("load", "replace", "connect", "emit true", "report"), phone.steps.toList())
    assertArrayEquals(watchHash, phone.pins.get())
    assertEquals(listOf("pairing key not usable: IllegalStateException"), phone.logged.toList())
  }

  @Test
  fun aLookForTheKeyThatThrowsReplacesItWithNoPinStored() {
    phone.onAskKey = {
      phone.onAskKey = {}
      throw KeyStoreException("busy")
    }
    assertNull(phone.outcomeOf(watch().qr))
    assertEquals(listOf("replace", "connect", "emit true", "report"), phone.steps.toList())
  }

  @Test
  fun aKeystoreThatIsDownForEverythingEndsAFirstPairing() {
    phone.onAskKey = { throw KeyStoreException("busy") }
    phone.onKey = { throw KeyStoreException("busy") }
    assertEquals(PairFailureKind.FAILED, phone.outcomeOf(watch().qr))
    assertEquals("the next is not busy", PairFailureKind.FAILED, phone.outcomeOf(watch().qr))
    assertEquals(listOf("replace", "report", "replace", "report"), phone.steps.toList())
    assertNull(phone.pins.get())
  }

  @Test
  fun anErrorOnTheWayToTheKeyMakesNoNewOne() {
    phone.onLoad = { throw OutOfMemoryError() }
    assertEquals(PairFailureKind.FAILED, phone.outcomeOf(watch().qr))
    phone.onLoad = {}
    phone.onAskKey = { throw OutOfMemoryError() }
    assertEquals(PairFailureKind.FAILED, phone.outcomeOf(watch().qr))
    assertEquals(listOf("load", "report", "report"), phone.steps.toList())
  }

  @Test
  fun aPinThatCannotBeReadMakesNoNewKey() {
    val pin = File(phone.dir, "link/${StoredNames.LINK_PIN_FILE}")
    pin.mkdirs()
    phone.onLoad = { throw IllegalStateException("the link identity has no certificate") }
    assertEquals(PairFailureKind.FAILED, phone.outcomeOf(watch().qr))
    assertEquals(listOf("report"), phone.steps.toList())
    pin.delete()
  }

  @Test
  fun aPinThatCannotBeLookedUpMakesNoNewKeyAndStays() {
    withOldPin()
    phone.onLoad = { throw IllegalStateException("the link identity has no certificate") }
    whileNotSearchable(File(phone.dir, "link")) { assertEquals(PairFailureKind.FAILED, phone.outcomeOf(watch().qr)) }
    assertEquals(listOf("report"), phone.steps.toList())
    assertOldPinStays()
  }

  @Test
  fun aStalePinThatCannotBeClearedEndsThePairingBeforeAKeyIsMade() {
    withOldPin()
    phone.hasKey = false
    phone.onClear = { throw IOException("cannot delete the pin") }
    assertEquals(PairFailureKind.FAILED, phone.outcomeOf(watch().qr))
    assertFalse("make" in phone.steps || "load" in phone.steps)
    assertArrayEquals(oldPin, phone.pins.get())
    assertEquals(listOf(false), phone.events.toList())
    phone.onClear = { it() }
  }

  /** The order of the locks: a status holds the pin store's monitor and asks for the key while the pairing stores its pin. */
  @Test
  fun aStatusThatAsksForTheKeyWhileThePinIsStoredHoldsUpNothingForGood() {
    withOldPin()
    val watch = watch()
    val asked = CountDownLatch(1)
    val go = CountDownLatch(1)
    var looks = 0
    val watchMay = CountDownLatch(1)
    watch.beforeStore = { watchMay.within("the status's question") }
    val call = phone.call(watch.qr)
    eventually("the session") { phone.sockets.isNotEmpty() }
    phone.onAskKey = {
      // The second look of a status is the one under the monitor.
      if (looks++ == 0) phone.hasKey = false else {
        asked.countDown()
        go.within("the key's answer")
        phone.hasKey = true
      }
    }
    val status = thread { phone.state.status() }
    asked.within("the question under the monitor")
    watchMay.countDown()
    eventually("the store waiting for the monitor") { phone.pairing.lock.isLocked }
    go.countDown()
    assertNull(call.outcome())
    status.join()
    assertArrayEquals(watchHash, phone.pins.get())
  }

  // Secrets.

  @Test
  fun noTextOfAFailureHoldsWhatTheCodeHolds() {
    val watch = watch()
    val told = CopyOnWriteArrayList<String>()
    phone.onConnect = { throw IOException("failed to connect to /127.0.0.1:${watch.port} with ${watch.qr}") }
    phone.outcomeOf(watch.qr)?.let { told += it.text }
    phone.onConnect = { it() }
    phone.onKey = { throw IllegalStateException(watch.qr) }
    phone.outcomeOf(watch.qr)?.let { told += it.text }
    phone.onKey = {}
    phone.newSession = { _, _, _, _, _, _, _ -> throw IllegalStateException(watch.qr) }
    phone.outcomeOf(watch.qr)?.let { told += it.text }
    assertEquals(listOf(PairFailureKind.UNREACHABLE.text, PairFailureKind.FAILED.text, PairFailureKind.FAILED.text), told.toList())
    assertEquals(listOf("pairing: IOException", "pairing key not usable: IllegalStateException", "pairing: IllegalStateException", "link session: IllegalStateException"), phone.logged.toList())
  }

  // Races.

  @Test
  fun aCancelAtAnyMomentLeavesAPinOnlyIfItReportsPaired() = race({ phone.pairing.cancel() }) { outcome ->
    assertTrue("$outcome", outcome == null || outcome == PairFailureKind.CANCELLED)
    assertEquals(outcome == null, phone.pins.get() != null)
    assertEquals(if (outcome == null) listOf(true) else emptyList(), phone.events.toList())
  }

  @Test
  fun anUnpairAtAnyMomentLeavesNoPinAndTheLastEventSaysSo() = race({ phone.state.unpair() }) { outcome ->
    assertTrue("$outcome", outcome == null || outcome == PairFailureKind.CANCELLED)
    assertNull(phone.pins.get())
    assertEquals(false, phone.events.last())
  }

  /** A pairing, and [act] on another thread from each step on that the phone's end passes. */
  private fun race(act: () -> Unit, check: (PairFailureKind?) -> Unit) {
    for (step in 0 until 6) {
      val watch = watch()
      val together = CyclicBarrier(2)
      val meet = { together.await(WAIT_S, TimeUnit.SECONDS).let { } }
      fun at(n: Int) = { if (n == step) meet() }
      phone.onKey = at(0)
      phone.onConnect = {
        at(1)()
        it()
        at(2)()
      }
      phone.onStart = {
        it()
        at(3)()
      }
      watch.beforeStore = at(4)
      phone.onCloseSocket = {
        // Only the driver's close: the act may close the socket itself, and would wait here for itself.
        if (step == 5 && Thread.currentThread().name == "link-session") {
          phone.onCloseSocket = {}
          meet()
        }
      }
      val acting = thread {
        meet()
        act()
      }
      val outcome = phone.outcomeOf(watch.qr)
      acting.join()
      check(outcome)
      phone.pins.clear()
      phone.events.clear()
    }
  }

  /** A call whose driver is held at the close of its socket, after the session's end, while [act] runs. */
  private fun heldAtItsEnd(qr: String = watch().qr, act: () -> Unit): PhoneEnd.Call {
    val closing = CountDownLatch(1)
    val go = CountDownLatch(1)
    phone.onCloseSocket = {
      closing.countDown()
      go.within("the close's turn")
    }
    val call = phone.call(qr)
    closing.within("the end of the session")
    act()
    assertFalse(call.isOver)
    go.countDown()
    return call
  }

  private class Silent : AutoCloseable {
    val spoken = CountDownLatch(1)
    private val listener = Listener { socket: Socket ->
      val input = socket.getInputStream()
      while (input.read() >= 0) spoken.countDown()
      socket.close()
    }
    val qr = Listener.qr(PairingKeys.watch.spkiHash(), ByteArray(16), listener.port)

    override fun close() = listener.close()
  }

  /** A peer that takes the connection and every byte, and never answers. */
  private fun silent() = opened(Silent())
}

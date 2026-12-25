package codes.madera.crossfog.link

import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout

/** [SessionDriver] over real loopback sockets, with real TLS. */
class SessionDriverTest {
  // For a call that must return at once and does not: every other wait has its own bound.
  @get:Rule
  val limit: Timeout = Timeout.seconds(4 * WAIT_S)

  @After
  fun noThreadIsLeft() = DriverEnd.noDriverThreads()

  @Volatile private var stored = false

  /** Runs [then] once the walk is kept. */
  private class SinkThen(private val then: () -> Unit) : ActivitySink {
    override fun store(offer: ActivityOffer): SaveResult = SaveResult.SAVED.also { then() }
  }

  private val walk = ItemRef(ItemKind.ACTIVITY, ACT_1)

  /** Small enough to need no wait, big enough to be cut anywhere: its frame has a body of [size] bytes, behind the 4-byte prefix. */
  private fun walkOf(size: Int) = activity(ACT_1, gpx = "g".repeat(size + 1 - Messages.encodedSize(activity(ACT_1, gpx = "g")).toInt()))

  private fun routeOf(size: Int) = route(ROUTE_A, gpx = "g".repeat(size + 1 - Messages.encodedSize(route(ROUTE_A, gpx = "g")).toInt()))

  // ---- a whole session ----

  @Test
  fun aPairingThenANormalSessionWithARouteAndAWalk() {
    val watchPins = MemoryPins()
    val phonePins = MemoryPins()
    val offer = PairingOffer(RealClock, PATIENT)
    val qr = offer.payload(TestKeys.watch.spkiHash(), "tcp:127.0.0.1:4242")
    Loopback().use { net ->
      val watch = DriverEnd(net.watch, PATIENT) { raw, e -> Sessions.pairingWatch(raw, TestKeys.watch, offer, watchPins, RealClock, PATIENT, e) }.start()
      val phone = DriverEnd(net.phone, PATIENT) { raw, e -> Sessions.pairingPhone(raw, TestKeys.phone, qr, phonePins, RealClock, PATIENT, e) }.start()
      assertEquals(CloseReason.PAIRING_COMPLETE, phone.end())
      assertEquals(CloseReason.PAIRING_COMPLETE, watch.end())
    }
    assertArrayEquals(TestKeys.phone.spkiHash(), watchPins.get())
    assertArrayEquals(TestKeys.watch.spkiHash(), phonePins.get())

    val sink = FakeSink()
    val saved = FakeWatchRoutes()
    DriverPair(routes = DriverRoutes(route()), outbox = DriverOutbox(activity()), sink = sink, watchRoutes = saved, phonePins = phonePins, watchPins = watchPins).start().use { p ->
      p.routes.delivered.within("the route's confirmation")
      p.outbox.deleted.within("the walk's confirmation")
      p.phone.driver.close()
      assertEquals(CloseReason.LOCAL, p.phone.end())
      assertEquals(CloseReason.PEER_CLOSED, p.watch.end())
      assertTrue("each end flushed the last it sent", p.phone.output.flushed && p.watch.output.flushed)
    }
    assertEquals(setOf(ACT_1), sink.stored.keys)
    assertEquals(setOf(ROUTE_A), saved.saved.keys)
  }

  @Test
  fun anItemQueuedLaterGoesOutOnWakeFromAnotherThread() {
    DriverPair().start().use { p ->
      p.awaitReady()
      p.phone.awaitBlockedRead()
      p.routes.late = route()
      p.phone.driver.wake()
      p.routes.delivered.within("the route's confirmation")
      p.watch.driver.close()
      assertEquals(CloseReason.LOCAL, p.watch.end())
      assertEquals(CloseReason.PEER_CLOSED, p.phone.end())
    }
  }

  @Test
  fun bothEndsSendAnItemOfTheBiggestSizeAtOnce() {
    val sink = FakeSink()
    val saved = FakeWatchRoutes()
    val p = DriverPair(routes = DriverRoutes(routeOf(Framing.MAX_FRAME_BYTES)), outbox = DriverOutbox(walkOf(Framing.MAX_FRAME_BYTES)), sink = sink, watchRoutes = saved)
    // Neither may take the other's item before its own is on the way, or they would only take turns.
    val bothSending = CountDownLatch(2)
    p.routes.onNext = { bothSending.countDown(); bothSending.within("both sending") }
    p.outbox.onNext = { bothSending.countDown(); bothSending.within("both sending") }
    p.start().use {
      p.routes.delivered.within("the route's confirmation")
      p.outbox.deleted.within("the walk's confirmation")
      p.watch.driver.close()
      p.watch.end()
      p.phone.end()
    }
    assertEquals(Framing.MAX_FRAME_BYTES.toLong(), Messages.encodedSize(sink.stored.getValue(ACT_1)))
    assertEquals(Framing.MAX_FRAME_BYTES.toLong(), Messages.encodedSize(saved.saved.getValue(ROUTE_A)))
  }

  // ---- a peer that goes silent and leaves the connection open ----

  @Test
  fun aPeerSilentInTheHandshakeEndsAtTheHandshakeLimit() {
    val config = PATIENT.copy(handshakeTimeoutMs = 300, closeTimeoutMs = 300)
    Loopback().use { net ->
      val phone = DriverEnd(net.phone, config) { raw, e ->
        Sessions.normalPhone(raw, TestKeys.phone, MemoryPins(TestKeys.watch.spkiHash()), FakePhoneRoutes(), FakeSink(), RealClock, config, e)
      }.start()
      assertEquals(CloseReason.TIMEOUT, phone.end())
      assertFalse("the peer never ended its side", phone.drained)
      assertTrue("nothing was left to send", phone.logged.isEmpty())
    }
  }

  @Test
  fun aPeerSilentHalfwayThroughAWalkIsClosedAfterTheSilenceLimit() {
    val config = PATIENT.copy(silenceTimeoutMs = 1_000, closeTimeoutMs = 300)
    val sink = FakeSink()
    val p = DriverPair(phoneConfig = config, outbox = DriverOutbox(walkOf(1_000_000)), sink = sink)
    val back = vanishAfter(p.watch, 300_000)
    p.start().use {
      assertEquals(CloseReason.LOCAL, p.phone.end(onlyThis = true))
      assertTrue("the walk had begun", p.phone.input.bytes >= 300_000)
      assertFalse("the peer never ended its side", p.phone.drained)
      assertTrue(sink.stored.isEmpty())
      back.countDown()
      p.watch.end()
    }
  }

  @Test
  fun aWalkThatTakesLongerThanTheSilenceLimitIsStored() {
    val sink = FakeSink()
    val p = DriverPair(phoneConfig = PATIENT.copy(silenceTimeoutMs = 1_000), outbox = DriverOutbox(activity(gpx = "g".repeat(160_000))), sink = sink)
    p.outbox.onNext = {
      // About ten TLS records, each sent in pieces.
      p.watch.output.send = { bytes ->
        bytes.toList().chunked(4_096).forEach {
          p.watch.socket.getOutputStream().write(it.toByteArray())
          Thread.sleep(60)
        }
      }
    }
    p.start().use {
      p.outbox.deleted.within("the walk's confirmation")
      assertEquals(setOf(ACT_1), sink.stored.keys)
      p.phone.driver.close()
      p.phone.end()
      p.watch.end()
    }
  }

  @Test
  fun aStoreSlowerThanTheSilenceLimitIsNotThePeersSilence() {
    val kept = CountDownLatch(2)
    val sink = SinkThen {
      if (kept.count == 2L) Thread.sleep(1_300)
      kept.countDown()
    }
    val p = DriverPair(phoneConfig = PATIENT.copy(silenceTimeoutMs = 1_000), outbox = DriverOutbox(activity(ACT_1), activity(ACT_2)), sink = sink)
    p.start().use {
      kept.within("the second walk")
      p.phone.driver.close()
      p.phone.end()
      p.watch.end()
    }
  }

  @Test
  fun anIdleSessionIsClosedAfterTheSilenceLimit() {
    val p = DriverPair(phoneConfig = PATIENT.copy(silenceTimeoutMs = 500))
    // one wake is one look at the queue, not a reason to stay
    p.phone.onReady = { p.phone.driver.wake() }
    p.start().use {
      assertEquals(CloseReason.LOCAL, p.phone.end(onlyThis = true))
      assertEquals("the phone was ready", 0L, p.phone.ready.count)
      assertEquals(CloseReason.PEER_CLOSED, p.watch.end())
    }
  }

  @Test
  fun aPeerThatStopsAnsweringEndsAtTheLimitForAConfirmationWhileTheReadIsBlocked() {
    val config = PATIENT.copy(confirmTimeoutMs = 500, closeTimeoutMs = 300)
    val p = DriverPair(phoneConfig = config, routes = DriverRoutes(route()))
    lateinit var back: CountDownLatch
    // the watch is ready, so its hello is out: from the route on it says nothing
    p.routes.onNext = {
      p.watch.ready.within("the watch's ready")
      back = vanishAfter(p.watch, 0)
    }
    p.start().use {
      assertEquals(CloseReason.TIMEOUT, p.phone.end(onlyThis = true))
      assertEquals(ItemRef(ItemKind.ROUTE, ROUTE_A), p.phone.infos.single().inFlight)
      assertFalse("the peer never ended its side", p.phone.drained)
      back.countDown()
      p.watch.end()
    }
  }

  @Test
  fun waitingForAConfirmationIsNotCutShortByTheSilenceLimit() {
    val config = PATIENT.copy(confirmTimeoutMs = 1_500, silenceTimeoutMs = 500, closeTimeoutMs = 300)
    val p = DriverPair(phoneConfig = config, routes = DriverRoutes(route()))
    lateinit var back: CountDownLatch
    p.routes.onNext = {
      p.watch.ready.within("the watch's ready")
      back = vanishAfter(p.watch, 0)
    }
    p.start().use {
      assertEquals(CloseReason.TIMEOUT, p.phone.end(onlyThis = true))
      back.countDown()
      p.watch.end()
    }
  }

  @Test
  fun aPeerThatKeepsSendingAndNeverConfirmsEndsAtTheLimitForAConfirmation() {
    val config = PATIENT.copy(confirmTimeoutMs = 500, closeTimeoutMs = 300)
    Loopback().use { net ->
      val phone = DriverEnd(net.phone, config) { raw, e ->
        Sessions.normalPhone(raw, TestKeys.phone, MemoryPins(TestKeys.watch.spkiHash()), DriverRoutes(route()), FakeSink(), RealClock, config, e)
      }.start()
      sendWalksWithoutReading(net) { phone.closed.count == 0L }
      assertEquals(CloseReason.TIMEOUT, phone.end())
      assertEquals(ItemRef(ItemKind.ROUTE, ROUTE_A), phone.infos.single().inFlight)
    }
  }

  @Test
  fun wakesThatNeverStopHoldOffNeitherATimeoutNorAClose() {
    val timed = DriverPair(phoneConfig = PATIENT.copy(confirmTimeoutMs = 500, closeTimeoutMs = 300), routes = DriverRoutes(route()))
    lateinit var back: CountDownLatch
    timed.routes.onNext = {
      timed.watch.ready.within("the watch's ready")
      back = vanishAfter(timed.watch, 0)
      wakeAtEveryLook(timed.phone)
    }
    timed.start().use {
      assertEquals(CloseReason.TIMEOUT, timed.phone.end(onlyThis = true))
      back.countDown()
      timed.watch.end()
    }
    val closed = DriverPair()
    wakeAtEveryLook(closed.phone)
    closed.start().use {
      closed.awaitReady()
      closed.phone.driver.close()
      assertEquals(CloseReason.LOCAL, closed.phone.end())
      closed.watch.end()
    }
  }

  /** The clock is read between the look at a close and the look at a wake, so from here on the driver never finds nothing to do. */
  private fun wakeAtEveryLook(end: DriverEnd) {
    end.onClock = { end.driver.wake() }
  }

  // ---- a peer that does not read ----

  /** A watch by hand, since a real one waits for each confirmation: it sends walk after walk and reads only the handshake. */
  private fun sendWalksWithoutReading(net: Loopback, until: () -> Boolean) {
    val output = net.watch.getOutputStream()
    val raw = object : ByteStream {
      override fun write(bytes: ByteArray) = output.write(bytes)

      override fun close() = Unit
    }
    var secured = false
    val trust = PinningTrustManager.pinned(MemoryPins(TestKeys.phone.spkiHash()))
    val tls = TlsSession(raw, Tls.engine(TestKeys.watch, trust, client = true), trust, RealClock, PATIENT, object : TlsListener {
      override fun onSecure() {
        secured = true
      }

      override fun onPlain(bytes: ByteArray, offset: Int, length: Int) = Unit

      override fun onEnd(end: TlsEnd) = Unit
    })
    tls.open()
    val buffer = ByteArray(4096)
    while (!secured) tls.onBytes(buffer, 0, net.watch.getInputStream().read(buffer))
    tls.write(frame(HELLO))
    val walk = frame(activity())
    val stop = RealClock.nowMillis() + WAIT_S * 1000
    try {
      while (!until() && RealClock.nowMillis() < stop) tls.write(walk)
    } catch (e: IOException) {
      // the phone closed the connection
    }
  }

  @Test
  fun aPeerThatSendsAndNeverReadsFillsTheQueueToItsLimitAndEndsTheSession() {
    val config = PATIENT.copy(closeTimeoutMs = 300)
    Loopback().use { net ->
      val phone = DriverEnd(net.phone, config) { raw, e ->
        Sessions.normalPhone(raw, TestKeys.phone, MemoryPins(TestKeys.watch.spkiHash()), FakePhoneRoutes(), FakeSink(), RealClock, config, e)
      }
      phone.driver.queueLimitBytes = 64 * 1024
      phone.start()
      sendWalksWithoutReading(net) { phone.closed.count == 0L }
      // the writer is still blocked: nobody reads, and the peer leaves its side open
      assertEquals(CloseReason.WRITE_FAILED, phone.end())
      assertFalse("the peer never ended its side", phone.drained)
      assertEquals(listOf(UNSENT), phone.logged.toList())
    }
  }

  @Test
  fun theBiggestItemWithAConfirmationBesideItFitsTheQueue() {
    val p = DriverPair(routes = DriverRoutes(routeOf(Framing.MAX_FRAME_BYTES)), outbox = DriverOutbox(activity()), sink = SinkThen { stored = true })
    val bothQueued = CountDownLatch(1)
    p.routes.onNext = {
      // the watch is ready, so the phone's hello is out and only what comes now is held back
      p.watch.ready.within("the watch's ready")
      p.phone.output.send = {
        bothQueued.within("the confirmation behind the route")
        p.phone.socket.getOutputStream().write(it)
      }
    }
    // the reader reads on only when the call that stored the walk has returned, its confirmation written
    p.phone.input.before = { if (stored) bothQueued.countDown() }
    p.start().use {
      p.routes.delivered.within("the route's confirmation")
      p.outbox.deleted.within("the walk's confirmation")
      p.phone.driver.close()
      assertEquals(CloseReason.LOCAL, p.phone.end())
      assertEquals(CloseReason.PEER_CLOSED, p.watch.end())
    }
    assertEquals("the limit an app gets", 32L * 1024 * 1024, p.phone.driver.queueLimitBytes)
  }

  @Test
  fun whatWasSentNoLongerCountsTowardsTheLimit() {
    val kept = CountDownLatch(3)
    val walks = listOf(ACT_1, ACT_2, ACT_3).map { activity(it, gpx = "g".repeat(200_000)) }
    val p = DriverPair(outbox = DriverOutbox(*walks.toTypedArray()), sink = SinkThen { kept.countDown() })
    p.watch.driver.queueLimitBytes = 300_000
    p.start().use {
      kept.within("the third walk")
      p.phone.driver.close()
      p.phone.end()
      assertEquals(CloseReason.PEER_CLOSED, p.watch.end())
    }
  }

  // ---- the end: what is still sent, and when it is over ----

  @Test
  fun aSmallMessageQueuedAtACloseArrivesWhileThePeerIsInTheMiddleOfALargeSend() {
    val saved = FakeWatchRoutes()
    val p = DriverPair(outbox = DriverOutbox(walkOf(Framing.MAX_FRAME_BYTES)), watchRoutes = saved)
    val held = CountDownLatch(1)
    val release = CountDownLatch(1)
    p.phone.input.before = {
      if (p.phone.input.bytes > 100_000) {
        held.countDown()
        release.within("the phone reading on")
        // time in which a watch that did not wait for its writer would close
        if (!stored) Thread.sleep(200)
        stored = true
      }
    }
    // queues the route's offer, and the close straight behind it
    p.routes.onNext = { p.phone.driver.close() }
    // by then the watch has read the phone's end, with most of its walk still to be sent
    p.watch.onClosed = { release.countDown() }
    p.start().use {
      held.within("the middle of the walk")
      p.routes.late = route()
      p.phone.driver.wake()
      assertEquals(CloseReason.LOCAL, p.phone.end())
      assertTrue("the phone read to the watch's end before it closed", p.phone.drained)
      assertEquals(CloseReason.PEER_CLOSED, p.watch.end())
      assertTrue("the watch sent all it had queued, though the phone had ended its side", p.phone.input.bytes > Framing.MAX_FRAME_BYTES)
    }
    assertEquals(setOf(ROUTE_A), saved.saved.keys)
  }

  @Test
  fun aPeerThatNeverReadsCannotHoldTheEndPastItsLimit() {
    val p = DriverPair(watchConfig = PATIENT.copy(closeTimeoutMs = 300), outbox = DriverOutbox(walkOf(Framing.MAX_FRAME_BYTES)))
    val held = CountDownLatch(1)
    val release = CountDownLatch(1)
    p.phone.input.before = {
      if (p.phone.input.bytes > 100_000) {
        held.countDown()
        release.within("the watch's end")
      }
    }
    p.start().use {
      held.within("the middle of the walk")
      p.watch.driver.close()
      assertEquals(CloseReason.LOCAL, p.watch.end(onlyThis = true))
      assertEquals(walk, p.watch.infos.single().inFlight)
      assertEquals(listOf(UNSENT), p.watch.logged.toList())
      release.countDown()
      p.phone.end()
    }
  }

  @Test
  fun aCloseFromAnotherThreadEndsASessionWhoseReadIsBlocked() {
    DriverPair().start().use { p ->
      p.awaitReady()
      p.phone.awaitBlockedRead()
      p.phone.driver.close()
      assertEquals(CloseReason.LOCAL, p.phone.end())
      assertEquals(CloseReason.PEER_CLOSED, p.watch.end())
    }
  }

  @Test
  fun aCloseAndAWakeFromAnotherThreadReturnWhileAStoreIsBlocked() {
    val storing = CountDownLatch(1)
    val release = CountDownLatch(1)
    val p = DriverPair(outbox = DriverOutbox(activity()), sink = SinkThen { storing.countDown(); release.within("the calls' return") })
    p.start().use {
      storing.within("the store")
      p.phone.driver.wake()
      p.phone.driver.close()
      release.countDown()
      assertEquals(CloseReason.LOCAL, p.phone.end())
      assertTrue(p.phone.logged.isEmpty())
      p.watch.end()
    }
  }

  @Test
  fun aPeerThatGoesOnSendingCannotHoldTheEndPastItsLimit() {
    val p = DriverPair(phoneConfig = PATIENT.copy(closeTimeoutMs = 300), outbox = DriverOutbox(walkOf(Framing.MAX_FRAME_BYTES)))
    val inTheWalk = CountDownLatch(1)
    // a slow link: the walk alone would take longer than the test waits
    p.phone.input.before = {
      if (p.phone.input.bytes > 100_000) {
        inTheWalk.countDown()
        Thread.sleep(50)
      }
    }
    p.start().use {
      inTheWalk.within("the middle of the walk")
      p.phone.driver.close()
      assertEquals(CloseReason.LOCAL, p.phone.end(onlyThis = true))
      assertFalse("the peer was still sending", p.phone.drained)
      p.watch.end()
    }
  }

  @Test
  fun aCloseFromReadyEndsTheSession() {
    val p = DriverPair()
    p.phone.onReady = { p.phone.driver.close() }
    p.start().use {
      assertEquals(CloseReason.LOCAL, p.phone.end())
      p.watch.end()
    }
  }

  @Test
  fun aCloseAndAWakeFromClosedWithChangeNothing() {
    val p = DriverPair()
    p.phone.onClosed = { p.phone.driver.close(); p.phone.driver.wake() }
    p.watch.onClosed = { p.watch.driver.close(); p.watch.driver.wake() }
    p.start().use {
      p.awaitReady()
      p.phone.driver.close()
      assertEquals(CloseReason.LOCAL, p.phone.end())
      assertEquals(CloseReason.PEER_CLOSED, p.watch.end())
    }
  }

  @Test
  fun aCloseBeforeTheStartEndsTheSessionAtOnce() {
    val p = DriverPair()
    p.phone.driver.close()
    p.start().use {
      assertEquals(CloseReason.LOCAL, p.phone.end())
      p.watch.end()
    }
  }

  // ---- what is thrown ----

  @Test
  fun aClosedWithThatThrowsFromATickStillEndsTheDriverOnce() {
    val config = PATIENT.copy(handshakeTimeoutMs = 200, closeTimeoutMs = 200)
    Loopback().use { net ->
      val phone = DriverEnd(net.phone, config) { raw, e ->
        Sessions.normalPhone(raw, TestKeys.phone, MemoryPins(TestKeys.watch.spkiHash()), FakePhoneRoutes(), FakeSink(), RealClock, config, e)
      }
      phone.onClosed = { throw IllegalStateException("secret") }
      phone.start()
      assertEquals(CloseReason.TIMEOUT, phone.end())
      assertEquals(listOf("link session: IllegalStateException"), phone.logged.toList())
    }
  }

  @Test
  fun aClosedWithThatThrowsFromAnEndOfStreamStillEndsTheDriverOnce() {
    val p = DriverPair()
    p.phone.onClosed = { throw IllegalStateException("secret") }
    p.start().use {
      p.awaitReady()
      p.watch.awaitBlockedRead()
      // no close_notify: the end of the stream is all the phone hears
      p.watch.socket.shutdownOutput()
      assertEquals(CloseReason.TLS_TRUNCATED, p.phone.end())
      assertEquals(listOf("link session: IllegalStateException"), p.phone.logged.toList())
      p.watch.end()
    }
  }

  @Test
  fun aClosedWithThatThrowsFromThePeersCloseNotifyIsLogged() {
    val p = DriverPair()
    p.phone.onClosed = { throw IllegalStateException("secret") }
    p.start().use {
      p.awaitReady()
      p.watch.driver.close()
      assertEquals(CloseReason.PEER_CLOSED, p.phone.end())
      assertEquals(listOf("link session: IllegalStateException"), p.phone.logged.toList())
      assertEquals(CloseReason.LOCAL, p.watch.end())
    }
  }

  @Test
  fun aReadyThatThrowsIsLoggedAndEndsTheSession() {
    val p = DriverPair()
    p.phone.onReady = { throw IllegalStateException("secret") }
    p.start().use {
      assertEquals(CloseReason.CALL_FAILED, p.phone.end())
      assertEquals(listOf("link session: IllegalStateException"), p.phone.logged.toList())
      assertEquals("the phone said close_notify", CloseReason.PEER_CLOSED, p.watch.end())
    }
  }

  @Test
  fun aReadThatThrowsIsTheEndOfTheStream() {
    val p = DriverPair()
    val seenWhileLogging = seenWhileLogging(p.phone, p.phone.closed)
    p.start().use {
      p.awaitReady()
      p.phone.awaitBlockedRead()
      p.watch.awaitBlockedRead()
      // a close that drops the connection instead of ending it: the phone's read gets a reset
      p.watch.socket.setSoLinger(true, 0)
      p.watch.socket.close()
      assertEquals(CloseReason.TLS_TRUNCATED, p.phone.end())
      assertEquals(listOf("link reader: SocketException"), p.phone.logged.toList())
      assertEquals("the session was told only after the line", listOf(false), seenWhileLogging)
      p.watch.end()
    }
  }

  @Test
  fun anErrorOutOfAStoreClosesTheSessionAndEndsTheDriver() {
    val sink = object : ActivitySink {
      override fun store(offer: ActivityOffer): SaveResult = throw OutOfMemoryError("secret")
    }
    DriverPair(outbox = DriverOutbox(activity()), sink = sink).start().use { p ->
      assertEquals(CloseReason.CALL_FAILED, p.phone.end())
      assertEquals(listOf("link session: OutOfMemoryError"), p.phone.logged.toList())
      assertEquals(CloseReason.PEER_CLOSED, p.watch.end())
      assertEquals(walk, p.watch.infos.single().inFlight)
    }
  }

  @Test
  fun anErrorInTheHandshakeEndsTheSessionAlsoWhenNothingCanBeSent() {
    val p = DriverPair()
    p.onPhoneRecord = { throw OutOfMemoryError("secret") }
    p.start().use {
      assertEquals(CloseReason.CALL_FAILED, p.phone.end(onlyThis = true))
      assertEquals(listOf("link session: OutOfMemoryError"), p.phone.logged.toList())
      assertEquals(CloseReason.TLS_FAILED, p.watch.end())
    }
  }

  @Test
  fun anExceptionFromTheTransportInTheHandshakeIsATlsFailure() {
    val p = DriverPair()
    p.onPhoneRecord = { throw IOException("secret") }
    p.start().use {
      assertEquals(CloseReason.TLS_FAILED, p.phone.end(onlyThis = true))
      assertTrue(p.phone.logged.isEmpty())
      assertEquals(CloseReason.TLS_FAILED, p.watch.end())
    }
  }

  @Test
  fun anItemThatRunsOutOfMemoryInEverySessionLetsTheOneBehindItGoOut() {
    val ledger = ItemLedger(MemoryLedgerStore(), ItemKind.ROUTE)
    val queue = FakePhoneRoutes()
    val big = route(ROUTE_A, gpx = "g".repeat(10_000))
    queue.queue(big)
    queue.queue(route(ROUTE_B))
    var refusals = 0

    fun session(): CloseInfo {
      val p = DriverPair(phoneRoutes = LedgerRoutes(queue) { ledger })
      p.phone.onClosed = { ledger.onClosed(p.phone.infos.last()) }
      // Only the big route fills a record this long, so what closes the session still goes out.
      p.onPhoneRecord = { if (it.size > 8_000) throw OutOfMemoryError("secret").also { refusals++ } }
      return p.start().use {
        p.phone.end(onlyThis = true)
        p.watch.end()
        assertEquals(listOf("link session: OutOfMemoryError"), p.phone.logged.toList())
        p.phone.infos.single()
      }
    }
    val first = ItemRef(ItemKind.ROUTE, ROUTE_A)
    repeat(3) {
      assertEquals(first, session().inFlight)
      assertTrue("nothing went out before the third end", queue.delivered.isEmpty())
    }
    // This one sends the second route, then tries the first again.
    val fourth = session()
    assertEquals(listOf(ROUTE_B), queue.delivered.map { it.first })
    assertEquals(CloseInfo(CloseReason.CALL_FAILED, null, first), fourth)
    assertEquals("the first is still queued", setOf(ROUTE_A), queue.queued.keys)
    assertEquals("each session tried the first once", 4, refusals)
  }

  @Test
  fun aSessionThatCannotBeMadeClosesTheStreamsAndEnds() {
    Loopback().use { net ->
      val phone = DriverEnd(net.phone, PATIENT) { _, _ -> throw IllegalStateException("secret") }.start()
      phone.ended.within("the end of the driver")
      assertEquals(listOf(listOf("closedWith was not heard")), phone.atEnd.toList())
      assertTrue(net.phone.isClosed)
      assertEquals(listOf("link session: IllegalStateException"), phone.logged.toList())
    }
  }

  @Test
  fun anErrorOutOfClosingTheSessionStillEndsTheDriver() {
    val config = PATIENT.copy(handshakeTimeoutMs = 200, closeTimeoutMs = 200)
    Loopback().use { net ->
      val phone = DriverEnd(net.phone, config) { raw, e ->
        val noClose = object : ByteStream by raw {
          override fun close() = throw OutOfMemoryError("secret")
        }
        Sessions.normalPhone(noClose, TestKeys.phone, MemoryPins(TestKeys.watch.spkiHash()), FakePhoneRoutes(), FakeSink(), RealClock, config, e)
      }.start()
      phone.ended.within("the end of the driver")
      assertEquals(listOf(listOf("closedWith was not heard")), phone.atEnd.toList())
    }
  }

  @Test
  fun aCloseNotifyThatRunsOutOfMemoryDoesNotHoldBackTheEnd() {
    DriverPair().start().use { p ->
      p.awaitReady()
      p.phone.awaitBlockedRead()
      p.onPhoneRecord = { throw OutOfMemoryError("secret") }
      p.phone.driver.close()
      assertEquals(CloseReason.LOCAL, p.phone.end(onlyThis = true))
      assertTrue(p.phone.logged.isEmpty())
      assertEquals("no close_notify came", CloseReason.TLS_TRUNCATED, p.watch.end())
    }
  }

  @Test
  fun aLogAndAStreamCloseThatThrowDoNotStopTheEnd() {
    val p = DriverPair()
    p.phone.onLog = { throw OutOfMemoryError("secret") }
    p.phone.closeStreams = {
      p.phone.socket.close()
      throw IOException("secret")
    }
    p.start().use {
      p.awaitReady()
      p.phone.driver.close()
      assertEquals(CloseReason.LOCAL, p.phone.end())
      p.watch.end()
    }
  }

  @Test
  fun anEndOfTheOutputThatThrowsDoesNotCutShortTheWaitForThePeer() {
    val p = DriverPair(outbox = DriverOutbox(walkOf(Framing.MAX_FRAME_BYTES)))
    val held = CountDownLatch(1)
    val outputEnded = CountDownLatch(1)
    p.phone.input.before = {
      if (p.phone.input.bytes > 100_000 && held.count > 0) {
        held.countDown()
        outputEnded.within("the end of the output")
        // time in which a driver that did not wait would close
        Thread.sleep(200)
      }
    }
    p.phone.endOutput = {
      p.phone.socket.shutdownOutput()
      outputEnded.countDown()
      throw IOException("secret")
    }
    p.start().use {
      held.within("the middle of the walk")
      p.phone.driver.close()
      assertEquals(CloseReason.LOCAL, p.phone.end())
      assertTrue("the phone read to the watch's end before it closed", p.phone.drained)
      assertEquals(listOf("link writer: IOException"), p.phone.logged.toList())
      p.watch.end()
    }
  }

  @Test
  fun anEndOfTheOutputCutShortByTheDriversOwnCloseIsNotNews() {
    val p = DriverPair(phoneConfig = PATIENT.copy(closeTimeoutMs = 200))
    val atTheEndOfTheOutput = CountDownLatch(1)
    val closing = CountDownLatch(1)
    // The limit for the end runs from here on, and a writer that still had something to send by then would rightly leave a line.
    p.phone.onClosed = { atTheEndOfTheOutput.within("the end of the output") }
    p.phone.endOutput = {
      atTheEndOfTheOutput.countDown()
      closing.within("the close of the streams")
      throw IOException("secret")
    }
    p.phone.closeStreams = {
      closing.countDown()
      p.phone.socket.close()
    }
    p.start().use {
      p.awaitReady()
      p.phone.driver.close()
      assertEquals(CloseReason.LOCAL, p.phone.end())
      assertTrue(p.phone.logged.isEmpty())
      p.watch.end()
    }
  }

  @Test
  fun anInterruptLeftBehindByTheCloseOfTheStreamsDoesNotBringTheEndForward() {
    val p = DriverPair(phoneConfig = PATIENT.copy(closeTimeoutMs = 200))
    val closing = CountDownLatch(1)
    p.phone.onReady = { p.phone.driver.close() }
    // the reader is the thread waited for first, and still busy when the streams are closed
    p.phone.input.before = {
      if (p.phone.ready.count == 0L) {
        closing.within("the close of the streams")
        Thread.sleep(300)
      }
    }
    p.phone.closeStreams = {
      p.phone.socket.close()
      Thread.currentThread().interrupt()
      closing.countDown()
    }
    p.start().use {
      assertEquals(CloseReason.LOCAL, p.phone.end())
      p.watch.end()
    }
  }

  @Test
  fun aClockThatThrowsAtTheEndStillClosesTheStreams() {
    val p = DriverPair()
    p.phone.onClosed = {
      // Without its wait at the end the driver closes at once, and a send still under way would log a line of its own.
      eventually("the writer's end") { p.phone.output.thread?.isAlive == false }
      p.phone.onClock = { throw IllegalStateException("secret") }
    }
    p.start().use {
      p.awaitReady()
      p.phone.driver.close()
      assertEquals(CloseReason.LOCAL, p.phone.end())
      assertEquals(listOf("link session: IllegalStateException"), p.phone.logged.toList())
      p.watch.end()
    }
  }

  @Test
  fun aThrowFromTheEndSignalIsLoggedAndGoesNoFurther() {
    val p = DriverPair()
    p.phone.onEnd = { throw IllegalStateException("secret") }
    p.start().use {
      p.awaitReady()
      p.phone.driver.close()
      assertEquals(CloseReason.LOCAL, p.phone.end())
      assertEquals(listOf("link session: IllegalStateException"), p.phone.logged.toList())
      p.watch.end()
    }
  }

  @Test
  fun anInterruptLeftBehindByTheAppStopsNothing() {
    val sink = object : ActivitySink {
      override fun store(offer: ActivityOffer): SaveResult = SaveResult.SAVED.also { Thread.currentThread().interrupt() }
    }
    val p = DriverPair(outbox = DriverOutbox(activity()), sink = sink)
    p.phone.onClosed = { Thread.currentThread().interrupt() }
    p.start().use {
      p.outbox.deleted.within("the walk's confirmation")
      p.watch.awaitBlockedRead()
      p.phone.driver.close()
      assertEquals(CloseReason.LOCAL, p.phone.end())
      assertEquals(CloseReason.PEER_CLOSED, p.watch.end())
      assertTrue(p.phone.logged.isEmpty())
    }
  }

  // ---- a peer that is refused ----

  @Test
  fun aWatchThePhoneDoesNotPinIsToldSoEveryTime() {
    repeat(20) {
      DriverPair(phonePins = MemoryPins(TestKeys.attacker.spkiHash()), outbox = DriverOutbox(activity())).start().use { p ->
        assertEquals("time $it", CloseReason.TLS_REFUSED, p.watch.end(onlyThis = true))
        assertEquals(CloseReason.TLS_FAILED, p.phone.end())
        assertEquals("the phone was never ready", 1L, p.phone.ready.count)
        assertEquals("the watch was never ready", 1L, p.watch.ready.count)
      }
    }
  }

  // ---- a send that fails ----

  @Test
  fun aWriteTheTransportRefusesOnAHealthySessionEndsItOnce() {
    DriverPair().start().use { p ->
      p.awaitReady()
      p.phone.awaitBlockedRead()
      p.onPhoneRecord = { throw IOException("secret") }
      p.routes.late = route()
      p.phone.driver.wake()
      assertEquals(CloseReason.WRITE_FAILED, p.phone.end(onlyThis = true))
      assertTrue(p.phone.logged.isEmpty())
      assertEquals(CloseReason.TLS_TRUNCATED, p.watch.end())
    }
  }

  @Test
  fun aSendThatFailsWhileTheReadIsBlockedEndsTheSession() {
    DriverPair().start().use { p ->
      p.awaitReady()
      p.phone.awaitBlockedRead()
      failOnTheNextFrame(p.phone)
      p.routes.late = route()
      p.phone.driver.wake()
      assertEquals(CloseReason.TLS_TRUNCATED, p.phone.end())
      assertEquals(ItemRef(ItemKind.ROUTE, ROUTE_A), p.phone.infos.single().inFlight)
      assertEquals(listOf("link writer: IOException"), p.phone.logged.toList())
      p.watch.end()
    }
  }

  @Test
  fun aSendThatFailsAfterClosedWithLeavesItsLine() {
    val p = DriverPair()
    val closing = CountDownLatch(1)
    val seenWhileLogging = seenWhileLogging(p.phone, closing)
    p.phone.closeStreams = {
      closing.countDown()
      p.phone.socket.close()
    }
    p.start().use {
      p.awaitReady()
      p.phone.awaitBlockedRead()
      p.phone.output.send = {
        p.phone.closed.within("closedWith")
        throw IOException("secret")
      }
      p.phone.driver.close()
      assertEquals(CloseReason.LOCAL, p.phone.end())
      assertEquals(listOf("link writer: IOException"), p.phone.logged.toList())
      assertEquals("the streams were closed only after the line", listOf(false), seenWhileLogging)
      p.watch.end()
    }
  }

  /**
   * Holds each line for a while and notes whether [next] came meanwhile: what a throw leads to must wait for its line,
   * or the line can be lost to it. Looking only for the line would fail now and then, not always.
   */
  private fun seenWhileLogging(end: DriverEnd, next: CountDownLatch): List<Boolean> {
    val seen = CopyOnWriteArrayList<Boolean>()
    end.onLog = { seen += next.await(300, TimeUnit.MILLISECONDS) }
    return seen
  }

  @Test
  fun aPeerThatGoesOnSendingCannotHoldASessionWhoseSendFailed() {
    val p = DriverPair(phoneConfig = PATIENT.copy(closeTimeoutMs = 300), outbox = DriverOutbox(walkOf(Framing.MAX_FRAME_BYTES)))
    val inTheWalk = CountDownLatch(1)
    // a slow link: the walk alone would take longer than the test waits
    p.phone.input.before = {
      if (p.phone.input.bytes > 100_000) {
        inTheWalk.countDown()
        Thread.sleep(50)
      }
    }
    p.start().use {
      inTheWalk.within("the middle of the walk")
      failOnTheNextFrame(p.phone)
      p.routes.late = route()
      p.phone.driver.wake()
      assertEquals(CloseReason.TLS_TRUNCATED, p.phone.end())
      p.watch.end()
    }
  }

  /** Fails with the frame's body, the last thing queued: a failure at its prefix would make the write of the body throw, and close the session by itself. */
  private fun failOnTheNextFrame(end: DriverEnd) {
    var writes = 0
    end.output.send = { if (++writes == 2) throw IOException("secret") else end.socket.getOutputStream().write(it) }
  }

  /**
   * The watch's walk is sent whole, then its writer throws with what the phone sent back still unread:
   * the reader is held from before the walk goes out until the failure is known, which is once more than
   * [unread] bytes wait for it.
   */
  private fun failAfterTheWalk(p: DriverPair, unread: Int) {
    var writes = -1
    var hold = false
    p.outbox.onNext = {
      // The phone is ready, so all the watch wrote before the walk has gone out: a frame is then two writes.
      p.phone.ready.within("the phone's ready")
      p.watch.output.send = { bytes ->
        p.watch.socket.getOutputStream().write(bytes)
        if (++writes == 1) {
          eventually("the phone's answer") { p.watch.socket.getInputStream().available() > unread }
          throw IOException("secret")
        }
      }
      hold = true
    }
    // The driver logs a failed send before it records it, so a log line would let the reader on too early. The writer ends only after.
    p.watch.input.before = { if (hold) eventually("the failed send") { p.watch.output.thread?.isAlive == false } }
  }

  @Test
  fun whatHadArrivedWhenASendFailedIsStillTaken() {
    val p = DriverPair(outbox = DriverOutbox(activity()))
    failAfterTheWalk(p, unread = 0)
    p.start().use {
      assertEquals(CloseReason.TLS_TRUNCATED, p.watch.end())
      assertEquals("the walk's confirmation was read", 0L, p.outbox.deleted.count)
      assertNull(p.watch.infos.single().inFlight)
      p.phone.end()
    }
  }

  @Test
  fun whatHadArrivedIsTakenHoweverLongTheStoresTakeOverIt() {
    val saved = FakeWatchRoutes()
    val routes = DriverRoutes()
    lateinit var p: DriverPair
    // Several chunks, so the reader has more to fetch after the slow call.
    val sink = SinkThen {
      routes.late = routeOf(60_000)
      p.phone.driver.wake()
    }
    p = DriverPair(outbox = DriverOutbox(activity()), routes = routes, sink = sink, watchRoutes = saved)
    p.outbox.onDelete = { Thread.sleep(1_300) }
    failAfterTheWalk(p, unread = 60_000)
    p.start().use {
      p.watch.end()
      assertEquals(setOf(ROUTE_A), saved.saved.keys)
      p.phone.end()
    }
  }

  @Test
  fun aWriteAfterASendFailedThrows() {
    val saved = FakeWatchRoutes()
    val routes = DriverRoutes()
    lateinit var p: DriverPair
    // The route goes out behind the walk's confirmation, so it is still unread when the send fails, and its own confirmation is the later write.
    val sink = object : ActivitySink {
      override fun store(offer: ActivityOffer): SaveResult {
        routes.late = routeOf(10_000)
        p.phone.driver.wake()
        return SaveResult.SAVED
      }
    }
    p = DriverPair(outbox = DriverOutbox(activity()), routes = routes, sink = sink, watchRoutes = saved)
    failAfterTheWalk(p, unread = 10_000)
    p.start().use {
      assertEquals(CloseReason.WRITE_FAILED, p.watch.end())
      assertEquals(setOf(ROUTE_A), saved.saved.keys)
      p.phone.end()
    }
  }

  /** From [bytes] on, [end] writes into nothing and leaves the connection open until the latch is counted down: a peer that went out of range. */
  private fun vanishAfter(end: DriverEnd, bytes: Int): CountDownLatch {
    val back = CountDownLatch(1)
    var sent = 0
    end.endOutput = {}
    end.closeStreams = {
      back.within("the test's leave to close")
      end.socket.close()
    }
    end.output.send = {
      if (sent < bytes) end.socket.getOutputStream().write(it)
      sent += it.size
    }
    return back
  }

  private companion object {
    const val UNSENT = "link session: ended with something unsent"
  }
}

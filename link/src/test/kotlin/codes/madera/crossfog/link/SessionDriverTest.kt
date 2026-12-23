package codes.madera.crossfog.link

import java.io.IOException
import java.util.concurrent.CountDownLatch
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

  private val walk = ItemRef(ItemKind.ACTIVITY, ACT_1)

  /** Small enough to need no wait, big enough to be cut anywhere: its frame is [size] bytes. */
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
  fun anIdleSessionIsClosedAfterTheSilenceLimit() {
    DriverPair(phoneConfig = PATIENT.copy(silenceTimeoutMs = 500)).start().use { p ->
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
      }
    }
    // queues the route's offer, and the close straight behind it
    p.routes.onNext = { p.phone.driver.close() }
    p.phone.onClosed = { release.countDown() }
    p.start().use {
      held.within("the middle of the walk")
      p.routes.late = route()
      p.phone.driver.wake()
      assertEquals(CloseReason.LOCAL, p.phone.end())
      assertTrue("the phone read to the watch's end before it closed", p.phone.drained)
      assertEquals(CloseReason.PEER_CLOSED, p.watch.end())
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
  fun aReadThatThrowsIsTheEndOfTheStream() {
    val p = DriverPair()
    p.start().use {
      p.awaitReady()
      p.phone.awaitBlockedRead()
      p.watch.awaitBlockedRead()
      // a close that drops the connection instead of ending it: the phone's read gets a reset
      p.watch.socket.setSoLinger(true, 0)
      p.watch.socket.close()
      assertEquals(CloseReason.TLS_TRUNCATED, p.phone.end())
      assertEquals("link reader: SocketException", p.phone.logged.first())
      p.watch.end()
    }
  }

  @Test
  fun anErrorOutOfAStoreClosesTheSessionAndEndsTheDriver() {
    val sink = object : ActivitySink {
      override fun store(offer: ActivityOffer): SaveResult = throw OutOfMemoryError("secret")
    }
    DriverPair(outbox = DriverOutbox(activity()), sink = sink).start().use { p ->
      assertEquals(CloseReason.LOCAL, p.phone.end())
      assertEquals(listOf("link session: OutOfMemoryError"), p.phone.logged.toList())
      assertEquals(CloseReason.PEER_CLOSED, p.watch.end())
      assertEquals(walk, p.watch.infos.single().inFlight)
    }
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

  // ---- a send that fails ----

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
    val failed = CountDownLatch(1)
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
    p.watch.input.before = { if (hold) failed.within("the failed send") }
    p.watch.onLog = { failed.countDown() }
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
}

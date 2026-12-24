package codes.madera.crossfog.link

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SessionsTest {
  private val clock = FakeClock()
  private val config = LinkConfig()

  private fun normal(phonePins: PinStore, watchPins: PinStore, phoneId: Identity = TestKeys.phone, watchId: Identity = TestKeys.watch): NormalSides {
    val s = NormalSides()
    s.phone = Sessions.normalPhone(s.phoneOut, phoneId, phonePins, s.routes, s.sink, clock, config, s.phoneEvents)
    s.watch = Sessions.normalWatch(s.watchOut, watchId, watchPins, s.watchRoutes, s.outbox, clock, config, s.watchEvents)
    s.rig = Rig(BuiltSide(s.phone, s.phoneOut), BuiltSide(s.watch, s.watchOut))
    return s
  }

  class NormalSides {
    val phoneOut = QueueStream()
    val watchOut = QueueStream()
    val routes = FakePhoneRoutes()
    val sink = FakeSink()
    val watchRoutes = FakeWatchRoutes()
    val outbox = FakeOutbox()
    val phoneEvents = InfoEvents()
    val watchEvents = InfoEvents()
    lateinit var phone: SecureSession
    lateinit var watch: SecureSession
    lateinit var rig: Rig
  }

  @Test
  fun aNormalSessionMovesARouteAndAnActivityOverTls() {
    val s = normal(MemoryPins(TestKeys.watch.spkiHash()), MemoryPins(TestKeys.phone.spkiHash()))
    s.routes.queue(route(ROUTE_A))
    s.outbox.queue(activity(ACT_1))
    s.rig.run()
    assertEquals(listOf(ROUTE_A), s.routes.delivered.map { it.first })
    assertTrue(ACT_1 in s.sink.stored)
    assertTrue(s.outbox.queued.isEmpty())
    assertEquals(1, s.phoneEvents.ready)
    assertEquals(1, s.watchEvents.ready)
  }

  @Test
  fun aNormalSessionWorksWhenTheBytesComeInAnyPieces() {
    for (chunking in Chunking.values()) {
      val s = normal(MemoryPins(TestKeys.watch.spkiHash()), MemoryPins(TestKeys.phone.spkiHash()))
      s.rig.chunking = chunking
      s.routes.queue(route(ROUTE_A))
      s.rig.run()
      assertEquals("$chunking", 1, s.routes.delivered.size)
    }
  }

  @Test
  fun anItemQueuedWhileIdleGoesOutOnWake() {
    val s = normal(MemoryPins(TestKeys.watch.spkiHash()), MemoryPins(TestKeys.phone.spkiHash()))
    s.rig.run()
    s.routes.queue(route(ROUTE_A))
    s.phone.wake()
    s.rig.settle()
    assertEquals(1, s.routes.delivered.size)
  }

  @Test
  fun aWatchThatDoesNotPinThePhoneIsRefusedAndNeverReportsReady() {
    val s = normal(MemoryPins(TestKeys.watch.spkiHash()), MemoryPins(TestKeys.attacker.spkiHash()))
    s.routes.queue(route(ROUTE_A))
    s.rig.run()
    assertEquals(0, s.phoneEvents.ready)
    assertEquals(0, s.watchEvents.ready)
    assertTrue(s.routes.delivered.isEmpty())
    for (info in s.phoneEvents.infos + s.watchEvents.infos) assertNull(info.inFlight)
    assertEquals(CloseReason.TLS_FAILED, s.watchEvents.infos.single().reason)
    assertEquals(1, s.phoneEvents.infos.size)
    assertEquals(TlsFailure.PIN, s.watch.failure)
  }

  @Test
  fun aPhoneThatDoesNotPinTheWatchRefusesAfterTheWatchHasAlreadyOpenedItsEndpoint() {
    // a TLS 1.3 client has finished its handshake before the server checks its certificate
    val s = normal(MemoryPins(TestKeys.attacker.spkiHash()), MemoryPins(TestKeys.phone.spkiHash()))
    s.outbox.queue(activity(ACT_1))
    s.rig.run()
    assertEquals(0, s.phoneEvents.ready)
    // the watch's endpoint did open and send its hello, but the phone's hello never came, so it never became ready
    assertTrue(s.sink.stored.isEmpty())
    assertEquals(1, s.phoneEvents.infos.size)
    assertEquals(TlsFailure.PIN, s.phone.failure)
    val watchEnd = s.watchEvents.infos.single()
    assertEquals(0, s.watchEvents.ready)
    assertNull(watchEnd.inFlight)
    assertEquals(CloseReason.TLS_REFUSED, watchEnd.reason)
    assertNull(watchEnd.failed)
  }

  @Test
  fun aHandshakeThatStallsTimesOutOnTick() {
    val s = normal(MemoryPins(TestKeys.watch.spkiHash()), MemoryPins(TestKeys.phone.spkiHash()))
    s.watch.open()
    clock.now += config.handshakeTimeoutMs + 1
    s.watch.tick()
    assertEquals(listOf(CloseReason.TIMEOUT), s.watchEvents.infos.map { it.reason })
    assertEquals(0, s.watchEvents.ready)
    assertNull(s.watch.nextDeadline())
  }

  @Test
  fun anAnswerThatNeverComesTimesOutTheReadySessionWithTheRouteInFlight() {
    val s = normal(MemoryPins(TestKeys.watch.spkiHash()), MemoryPins(TestKeys.phone.spkiHash()))
    s.rig.run()
    // the watch hears the offer but its answers no longer reach the phone
    s.rig.toServer = { null }
    s.routes.queue(route(ROUTE_A))
    s.phone.wake()
    s.rig.settle()
    assertEquals(clock.nowMillis() + config.confirmTimeoutMs, s.phone.nextDeadline())
    clock.now += config.confirmTimeoutMs
    s.phone.tick()
    val info = s.phoneEvents.infos.single()
    assertEquals(CloseReason.TIMEOUT, info.reason)
    assertEquals(ItemRef(ItemKind.ROUTE, ROUTE_A), info.inFlight)
  }

  @Test
  fun thePhoneIsTheTlsServerAndTheWatchTheClientInANormalSession() {
    val s = normal(MemoryPins(TestKeys.watch.spkiHash()), MemoryPins(TestKeys.phone.spkiHash()))
    s.phone.open()
    s.watch.open()
    // a server waits for the client's hello; the client speaks first
    assertTrue(s.phoneOut.queue.isEmpty())
    assertTrue(s.watchOut.queue.isNotEmpty())
  }

  @Test
  fun theWatchIsTheTlsServerAndThePhoneTheClientInAPairingSession() {
    val offer = PairingOffer(clock, config)
    val qr = offer.payload(TestKeys.watch.spkiHash(), "rfcomm")
    val watchOut = QueueStream()
    val phoneOut = QueueStream()
    val watch = Sessions.pairingWatch(watchOut, TestKeys.watch, offer, MemoryPins(), clock, config, InfoEvents())
    val phone = Sessions.pairingPhone(phoneOut, TestKeys.phone, qr, MemoryPins(), clock, config, InfoEvents())
    watch.open()
    phone.open()
    assertTrue(watchOut.queue.isEmpty())
    assertTrue(phoneOut.queue.isNotEmpty())
  }

  @Test
  fun aSessionThatEndsBeforeTheHandshakeIsDoneReportsItsReasonOnce() {
    val s = normal(MemoryPins(TestKeys.watch.spkiHash()), MemoryPins(TestKeys.phone.spkiHash()))
    s.phone.open()
    s.phone.onTransportClosed()
    val info = s.phoneEvents.infos.single()
    assertNull(info.failed)
    assertNull(info.inFlight)
    assertEquals(CloseReason.TLS_FAILED, info.reason)
    s.phone.onTransportClosed()
    assertEquals(1, s.phoneEvents.infos.size)
    assertEquals(0, s.phoneEvents.ready)
  }

  @Test
  fun aCutAfterTheOfferNamesTheRouteInFlightOnThePhone() {
    val s = normal(MemoryPins(TestKeys.watch.spkiHash()), MemoryPins(TestKeys.phone.spkiHash()))
    s.routes.queue(route(ROUTE_A))
    s.watchRoutes.failIds += ROUTE_A
    s.rig.deliverEof = true
    s.rig.run()
    val phoneEnd = s.phoneEvents.infos.single()
    assertEquals(ItemRef(ItemKind.ROUTE, ROUTE_A), phoneEnd.inFlight)
    assertEquals(ItemRef(ItemKind.ROUTE, ROUTE_A), s.watchEvents.infos.single().failed)
  }

  @Test
  fun nextDeadlineIsTheHandshakeWaitAndNothingOnceTheSessionIsOver() {
    val s = normal(MemoryPins(TestKeys.watch.spkiHash()), MemoryPins(TestKeys.phone.spkiHash()))
    s.outbox.queue(activity(ACT_1))
    s.sink.fail = true
    // a client's handshake clock starts when it opens
    s.watch.open()
    assertEquals(clock.nowMillis() + config.handshakeTimeoutMs, s.watch.nextDeadline())
    s.phone.open()
    s.rig.run(open = false)
    // the sink threw, so the session is over and no timer runs
    assertNull(s.watch.nextDeadline())
  }

  @Test
  fun closingBeforeTheHandshakeReportsLocalOnce() {
    val s = normal(MemoryPins(TestKeys.watch.spkiHash()), MemoryPins(TestKeys.phone.spkiHash()))
    s.watch.open()
    s.watch.close()
    s.watch.close()
    s.watch.onTransportClosed()
    val info = s.watchEvents.infos.single()
    assertEquals(CloseReason.LOCAL, info.reason)
    assertEquals(0, s.watchEvents.ready)
  }

  @Test
  fun closingAfterTlsAlreadyReportedAnEndReportsNothingMore() {
    val s = normal(MemoryPins(TestKeys.watch.spkiHash()), MemoryPins(TestKeys.phone.spkiHash()))
    s.watch.open()
    s.watch.onTransportClosed()
    assertEquals(1, s.watchEvents.infos.size)
    s.watch.close()
    assertEquals(1, s.watchEvents.infos.size)
  }

  @Test
  fun closingAReadySessionReportsLocalThroughTheEndpoint() {
    val s = normal(MemoryPins(TestKeys.watch.spkiHash()), MemoryPins(TestKeys.phone.spkiHash()))
    s.rig.run()
    s.watch.close()
    s.watch.close()
    assertEquals(listOf(CloseReason.LOCAL), s.watchEvents.infos.map { it.reason })
  }

  /** Fails the [n]th write (counting from 1) and every one after it; writes before that go to [inner]. */
  private class FailFrom(private val inner: QueueStream, private val n: Int) : ByteStream {
    private var count = 0

    override fun write(bytes: ByteArray) {
      if (++count >= n) throw java.io.IOException("write failed")
      inner.write(bytes)
    }

    override fun close() = inner.close()
  }

  @Test
  fun aCloseFromTheHandlerOfAFailedWriteReportsNothingMore() {
    var sawWriteFailed = false
    // which raw write carries the hello is not fixed, so every position is tried
    for (n in 1..8) {
      val out = QueueStream()
      val serverOut = QueueStream()
      lateinit var client: SecureSession
      val infos = mutableListOf<CloseInfo>()
      val events = object : LinkEvents {
        var ready = 0

        override fun ready() {
          ready++
        }

        override fun closed(reason: CloseReason, itemId: String?) = Unit

        override fun closedWith(info: CloseInfo) {
          infos += info
          client.close()
        }
      }
      client = Sessions.normalWatch(FailFrom(out, n), TestKeys.watch, MemoryPins(TestKeys.phone.spkiHash()), FakeWatchRoutes(), FakeOutbox(), clock, config, events)
      val server = Sessions.normalPhone(serverOut, TestKeys.phone, MemoryPins(TestKeys.watch.spkiHash()), FakePhoneRoutes(), FakeSink(), clock, config, InfoEvents())
      Rig(BuiltSide(server, serverOut), BuiltSide(client, out)).run()
      // a position past the session's last write fails nothing and the session stays open
      assertTrue("write $n", infos.size <= 1)
      if (infos.singleOrNull()?.reason == CloseReason.WRITE_FAILED) sawWriteFailed = true
    }
    assertTrue(sawWriteFailed)
  }

  @Test
  fun aPairingSessionCommitsBothPinsOverTls() {
    val offer = PairingOffer(clock, config)
    val watchPins = MemoryPins()
    val phonePins = MemoryPins()
    val qr = offer.payload(TestKeys.watch.spkiHash(), "tcp:192.168.1.5:4242")
    val watchOut = QueueStream()
    val phoneOut = QueueStream()
    val watchEvents = InfoEvents()
    val phoneEvents = InfoEvents()
    val watch = Sessions.pairingWatch(watchOut, TestKeys.watch, offer, watchPins, clock, config, watchEvents)
    val phone = Sessions.pairingPhone(phoneOut, TestKeys.phone, qr, phonePins, clock, config, phoneEvents)
    Rig(BuiltSide(watch, watchOut), BuiltSide(phone, phoneOut)).run()
    assertArrayEquals(TestKeys.phone.spkiHash(), watchPins.get())
    assertArrayEquals(TestKeys.watch.spkiHash(), phonePins.get())
    assertEquals(CloseReason.PAIRING_COMPLETE, watchEvents.infos.single().reason)
    assertEquals(CloseReason.PAIRING_COMPLETE, phoneEvents.infos.single().reason)
  }

  @Test
  fun aPhoneThatScannedAnotherWatchesQrPairsNothing() {
    val offer = PairingOffer(clock, config)
    val watchPins = MemoryPins()
    val phonePins = MemoryPins()
    val qr = offer.payload(TestKeys.attacker.spkiHash(), "rfcomm")
    val watchOut = QueueStream()
    val phoneOut = QueueStream()
    val watchEvents = InfoEvents()
    val phoneEvents = InfoEvents()
    val watch = Sessions.pairingWatch(watchOut, TestKeys.watch, offer, watchPins, clock, config, watchEvents)
    val phone = Sessions.pairingPhone(phoneOut, TestKeys.phone, qr, phonePins, clock, config, phoneEvents)
    Rig(BuiltSide(watch, watchOut), BuiltSide(phone, phoneOut)).run()
    assertNull(watchPins.get())
    assertNull(phonePins.get())
    assertEquals(0, phoneEvents.ready)
  }

  /** The numbers are guesses; what they are for is not. */
  @Test
  fun theWifiLimitsLeaveRoomForTheBiggestItemsAndHaveTheWatchEndAQuietSession() {
    for (limits in listOf(WifiLimits.PHONE, WifiLimits.WATCH)) {
      assertTrue("16 MiB each way at 190 kB/s", limits.confirmTimeoutMs * 190 >= 2L * Framing.MAX_FRAME_BYTES)
    }
    assertTrue(WifiLimits.WATCH.silenceTimeoutMs < WifiLimits.PHONE.silenceTimeoutMs)
  }
}

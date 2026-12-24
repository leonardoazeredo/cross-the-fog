package codes.madera.crossfog.link

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class TlsSessionTest {
  @Test
  fun aPinnedSessionIsSecureOnTls13AndBothEndpointsOpen() {
    val n = NormalRig()
    n.rig.run()
    assertTrue(n.phone.secured && n.watch.secured)
    assertEquals(1, n.phone.events.ready)
    assertEquals(1, n.watch.events.ready)
    assertEquals("TLSv1.3", n.phone.session.protocolForTest())
  }

  @Test
  fun aUnpairedWatchIsRefusedAndNoByteReachesThePhoneEndpoint() {
    val n = NormalRig(phonePins = MemoryPins())
    n.rig.run()
    assertNull(n.phone.endpoint)
    assertEquals(0, n.phone.plainBytes)
    assertEquals(TlsEnd.FAILED, n.phone.end)
    assertEquals(TlsFailure.PIN, n.phone.session.failure)
    assertEquals(TlsFailure.PIN, n.phone.failureAtEnd)
  }

  @Test
  fun aClientTheServerRefusesFinishesItsHandshakeFirstThenLearnsItWasRefused() {
    val n = NormalRig(phonePins = MemoryPins(TestKeys.attacker.spkiHash()))
    n.rig.run()
    // TLS 1.3: the watch (client) is secure before the phone has checked its certificate, so its endpoint opened and wrote a hello ...
    assertTrue(n.watch.secured)
    assertTrue(n.watch.endpoint != null)
    // ... which the phone never read, and the refusal reaches the watch as an alert before any message from the phone.
    assertNull(n.phone.endpoint)
    assertEquals(0, n.phone.plainBytes)
    assertEquals(TlsEnd.REFUSED, n.watch.end)
    assertEquals(listOf(CloseReason.TLS_REFUSED), n.watch.events.closed)
  }

  @Test
  fun aPinThatCannotBeReadEndsTheHandshakeAndReadsAsARefusalOnTheWatch() {
    val unreadable = object : PinStore by MemoryPins() {
      override fun get(): ByteArray? = throw java.io.IOException("gone")
    }
    val n = NormalRig(phonePins = unreadable)
    n.rig.run()
    assertNull(n.phone.endpoint)
    assertEquals(TlsEnd.FAILED, n.phone.end)
    assertNull(n.phone.session.failure)
    assertEquals(listOf(CloseReason.TLS_REFUSED), n.watch.events.closed)
  }

  @Test
  fun aClientThatLosesTheStreamAfterItsHandshakeWithNoAlertAndNoMessageIsNotToldItWasRefused() {
    val n = NormalRig()
    n.rig.toClient = { if (n.watch.secured) null else it }
    n.rig.run()
    assertTrue(n.watch.secured)
    n.watch.session.onTransportClosed()
    assertEquals(TlsEnd.TRUNCATED, n.watch.end)
    assertEquals(listOf(CloseReason.TLS_TRUNCATED), n.watch.events.closed)
  }

  @Test
  fun aServerThatIsNotThePinnedKeyIsRefusedByTheClientBeforeItsEndpointOpens() {
    val n = NormalRig(watchPins = MemoryPins(TestKeys.attacker.spkiHash()))
    n.rig.run()
    assertEquals(false, n.watch.secured)
    assertNull(n.watch.endpoint)
    assertEquals(TlsEnd.FAILED, n.watch.end)
    assertEquals(TlsFailure.PIN, n.watch.session.failure)
    assertEquals(0, n.watch.plainBytes)
  }

  @Test
  fun aPeerThatOffersOnlyTls12IsRefusedAndNothingReachesAnEndpoint() {
    val clock = FakeClock()
    val config = LinkConfig()
    val phonePins = MemoryPins(TestKeys.watch.spkiHash())
    val phone = Peer(TestKeys.phone, false, PinningTrustManager.pinned(phonePins), clock, config, { s, e -> PhoneEndpoint(s, clock, FakePhoneRoutes(), FakeSink(), e, config) })
    val watchTrust = PinningTrustManager.pinned(MemoryPins(TestKeys.phone.spkiHash()))
    val watch = Peer(TestKeys.watch, true, watchTrust, clock, config, { s, e -> WatchEndpoint(s, clock, FakeWatchRoutes(), FakeOutbox(), e, config) }, tls12Engine(TestKeys.watch, watchTrust, true))
    Rig(phone, watch).run()
    assertEquals(false, phone.secured)
    assertEquals(false, watch.secured)
    assertNull(phone.endpoint)
    assertNull(watch.endpoint)
    assertEquals(TlsEnd.FAILED, phone.end)
  }

  @Test
  fun aClientWithNoCertificateIsRefused() {
    val clock = FakeClock()
    val config = LinkConfig()
    val phone = Peer(TestKeys.phone, false, PinningTrustManager.pinned(MemoryPins(TestKeys.watch.spkiHash())), clock, config, { s, e -> PhoneEndpoint(s, clock, FakePhoneRoutes(), FakeSink(), e, config) })
    val trust = PinningTrustManager.pinned(MemoryPins(TestKeys.phone.spkiHash()))
    val context = javax.net.ssl.SSLContext.getInstance("TLSv1.3").apply { init(null, arrayOf(trust), null) }
    val bare = context.createSSLEngine().apply { useClientMode = true; enabledProtocols = arrayOf("TLSv1.3") }
    val watch = Peer(TestKeys.watch, true, trust, clock, config, { s, e -> WatchEndpoint(s, clock, FakeWatchRoutes(), FakeOutbox(), e, config) }, bare)
    Rig(phone, watch).run()
    assertNull(phone.endpoint)
    assertEquals(0, phone.plainBytes)
    assertEquals(TlsEnd.FAILED, phone.end)
  }

  @Test
  fun everySessionChecksThePinAgainSoNothingIsResumed() {
    val pins = MemoryPins(TestKeys.watch.spkiHash())
    val watchPins = MemoryPins(TestKeys.phone.spkiHash())
    val first = NormalRig(phonePins = pins, watchPins = watchPins)
    first.rig.run()
    assertTrue(first.phone.secured)
    pins.clear()
    val second = NormalRig(phonePins = pins, watchPins = watchPins)
    second.rig.run()
    assertEquals(false, second.phone.secured)
    assertNull(second.phone.endpoint)
  }

  @Test
  fun aStreamThatEndsWithoutCloseNotifyIsReportedAsTruncated() {
    val n = NormalRig()
    n.rig.run()
    n.phone.session.onTransportClosed()
    assertEquals(TlsEnd.TRUNCATED, n.phone.end)
    assertEquals(CloseReason.TLS_TRUNCATED, n.phone.events.closed.single())
  }

  @Test
  fun aCloseNotifyIsACleanEndAndTheEndpointSeesPeerClosed() {
    val n = NormalRig()
    n.rig.run()
    n.watch.endpoint!!.close()
    n.rig.settle()
    assertEquals(TlsEnd.CLEAN, n.phone.end)
    assertEquals(CloseReason.PEER_CLOSED, n.phone.events.closed.single())
  }

  @Test
  fun plaintextBeforeTheHandshakeIsFinishedThrows() {
    val n = NormalRig()
    assertThrows(IllegalStateException::class.java) { n.watch.session.write(byteArrayOf(1)) }
    assertEquals(0, n.watch.out.writes)
  }

  @Test
  fun aPeerThatConnectsAndSaysNothingTimesOut() {
    val n = NormalRig()
    n.phone.session.open()
    assertEquals(n.config.handshakeTimeoutMs, n.phone.session.nextDeadline())
    n.clock.now = n.config.handshakeTimeoutMs
    n.phone.session.tick()
    assertEquals(TlsEnd.TIMEOUT, n.phone.end)
    assertNull(n.phone.session.nextDeadline())
  }

  @Test
  fun aBigItemGoesOutRecordByRecordNotAsOneBuffer() {
    val n = NormalRig()
    n.phoneRoutes.queue(route(ROUTE_A, "<gpx>" + "x".repeat(200_000) + "</gpx>"))
    n.rig.run()
    assertTrue(n.phone.out.writes >= 12)
    assertEquals(setOf(ROUTE_A), n.watchRoutes.saved.keys)
  }

  @Test
  fun theHandshakeTimeoutIsOverOnceTheSessionIsSecure() {
    val n = NormalRig()
    n.rig.run()
    n.clock.now = n.config.handshakeTimeoutMs + 1
    n.phone.session.tick()
    n.watch.session.tick()
    assertNull(n.phone.end)
    assertNull(n.watch.end)
    assertNull(n.phone.session.nextDeadline())
  }

  @Test
  fun aClientThatHasHeardFromTheServerAndLosesTheStreamIsTruncatedNotRefused() {
    val n = NormalRig()
    n.rig.run()
    assertTrue(n.watch.plainBytes > 0)
    n.watch.session.onTransportClosed()
    assertEquals(TlsEnd.TRUNCATED, n.watch.end)
  }

  @Test
  fun aRefusedClientLearnsItFromTheAlertAloneWithNoEndOfStream() {
    val n = NormalRig(phonePins = MemoryPins(TestKeys.attacker.spkiHash()))
    n.rig.deliverEof = false
    n.rig.run()
    assertEquals(TlsEnd.REFUSED, n.watch.end)
  }

  @Test
  fun aClientWhoseServerFailedMidSessionAfterTalkingIsNotToldItWasRefused() {
    val n = NormalRig()
    n.rig.run()
    // a late alert (the server's engine fails on garbage) after the client heard the server
    val record = byteArrayOf(0x17, 3, 3, 0, 32) + ByteArray(32) { 9 }
    n.phone.session.onBytes(record, 0, record.size)
    n.rig.settle()
    assertEquals(TlsEnd.FAILED, n.phone.end)
    assertNotNull(n.watch.end)
    assertTrue(n.watch.end != TlsEnd.REFUSED)
  }

  @Test
  fun bothEnginesAreLimitedToTls13() {
    for (client in listOf(true, false)) {
      assertEquals(listOf("TLSv1.3"), Tls.engine(TestKeys.phone, PinningTrustManager.acceptingAnyKey(), client).enabledProtocols.toList())
    }
  }

  @Test
  fun theProtocolCheckAfterTheHandshakeRefusesTls12EvenWhenTheEngineAllowedIt() {
    val clock = FakeClock()
    val config = LinkConfig()
    val phoneTrust = PinningTrustManager.pinned(MemoryPins(TestKeys.watch.spkiHash()))
    val phone = Peer(TestKeys.phone, false, phoneTrust, clock, config, { s, e -> PhoneEndpoint(s, clock, FakePhoneRoutes(), FakeSink(), e, config) }, tls12Engine(TestKeys.phone, phoneTrust, false, arrayOf("TLSv1.2", "TLSv1.3")))
    val watchTrust = PinningTrustManager.pinned(MemoryPins(TestKeys.phone.spkiHash()))
    val watch = Peer(TestKeys.watch, true, watchTrust, clock, config, { s, e -> WatchEndpoint(s, clock, FakeWatchRoutes(), FakeOutbox(), e, config) }, tls12Engine(TestKeys.watch, watchTrust, true))
    Rig(phone, watch).run()
    assertEquals(TlsFailure.PROTOCOL, phone.session.failure)
    assertEquals(false, phone.secured)
    assertNull(phone.endpoint)
  }

  @Test
  fun aWriteAfterTheSessionWasClosedThrows() {
    val n = NormalRig()
    n.rig.run()
    n.watch.session.close()
    assertThrows(java.io.IOException::class.java) { n.watch.session.write(byteArrayOf(1)) }
  }

  @Test
  fun aWriteAfterThePeersCloseNotifyThrowsAndSendsNothing() {
    val n = NormalRig()
    n.rig.run()
    n.watch.session.close()
    n.rig.settle()
    assertEquals(TlsEnd.CLEAN, n.phone.end)
    // The end closed the transport, which would refuse the write by itself; only the session may here.
    n.phone.out.closed = false
    val writes = n.phone.out.writes
    assertThrows(java.io.IOException::class.java) { n.phone.session.write(byteArrayOf(1)) }
    assertEquals(writes, n.phone.out.writes)
  }

  @Test
  fun aCloseWhoseCloseNotifyThrowsStillClosesTheTransport() {
    for (thrown in listOf(java.io.IOException("gone"), OutOfMemoryError("secret"))) {
      val n = NormalRig()
      n.rig.run()
      n.phone.out.onWrite = { throw thrown }
      n.phone.session.close()
      assertTrue("${thrown.javaClass}", n.phone.out.closed)
      assertThrows(java.io.IOException::class.java) { n.phone.session.write(byteArrayOf(1)) }
    }
  }

  @Test
  fun aThrowFromTheListenerGoesOutAsItIsAndIsNoTlsFailure() {
    for (callback in listOf("onSecure", "onPlain", "onEnd")) {
      val thrown = IllegalStateException("secret")
      val out = QueueStream()
      val ends = mutableListOf<TlsEnd>()
      var writes = -1
      fun reached(name: String) {
        if (name != callback) return
        writes = out.writes
        throw thrown
      }
      val trust = PinningTrustManager.pinned(MemoryPins(TestKeys.watch.spkiHash()))
      val session = TlsSession(out, Tls.engine(TestKeys.phone, trust, client = false), trust, FakeClock(), LinkConfig(), object : TlsListener {
        override fun onSecure() = reached("onSecure")

        override fun onPlain(bytes: ByteArray, offset: Int, length: Int) = reached("onPlain")

        override fun onEnd(end: TlsEnd) {
          ends += end
          reached("onEnd")
        }
      })
      val phone = object : RigSide {
        override val out = out

        override fun open() = session.open()

        override fun onBytes(bytes: ByteArray, offset: Int, length: Int) = session.onBytes(bytes, offset, length)

        override fun onTransportClosed() = session.onTransportClosed()
      }
      // the watch says hello, then close_notify
      val watch = NormalRig().watch
      val got = assertThrows(callback, IllegalStateException::class.java) {
        Rig(phone, watch).apply { run() }.also { watch.session.close() }.settle()
      }
      assertSame(callback, thrown, got)
      assertEquals("$callback: nothing was sent about it", writes, out.writes)
      assertEquals(callback, if (callback == "onEnd") listOf(TlsEnd.CLEAN) else emptyList(), ends)
    }
  }

  @Test
  fun theAlertGoesOutAlsoWhenTheEngineDoesNotAskForAWrap() {
    val n = NormalRig(
      phonePins = MemoryPins(TestKeys.attacker.spkiHash()),
      phoneEngine = { trust -> StandInEngine(Tls.engine(TestKeys.phone, trust, client = false), trust) },
    )
    n.rig.deliverEof = false
    n.rig.run()
    assertEquals(listOf(TlsEnd.FAILED), n.phone.ends)
    assertEquals(listOf(TlsEnd.REFUSED), n.watch.ends)
    assertEquals(false, n.phone.secured)
    assertNull(n.phone.endpoint)
    assertEquals(TlsFailure.PIN, n.phone.failureAtEnd)
  }

  @Test
  fun aWriteThatFailsInTheHandshakeEndsItAndTheAlertBehindItDoesNotFinishIt() {
    for (side in listOf("phone", "watch")) {
      var tried = 0
      for (nth in 1..20) {
        val n = NormalRig()
        val peer = if (side == "phone") n.phone else n.watch
        var writes = 0
        peer.out.onWrite = { if (!peer.secured && ++writes == nth) throw java.io.IOException("gone") }
        n.rig.run()
        // every write of its handshake has had its turn
        if (writes < nth) break
        tried++
        assertEquals("$side, write $nth", false, peer.secured)
        assertNull("$side, write $nth", peer.endpoint)
        assertEquals("$side, write $nth", listOf(TlsEnd.FAILED), peer.ends)
      }
      assertTrue("$side: $tried", tried in 2 until 20)
    }
  }

  @Test(timeout = WAIT_S * 1000)
  fun aWriteThatFailsOnASecureSessionWithAHealthyEngineEndsItOnce() {
    var engine: StandInEngine? = null
    val n = NormalRig(phoneEngine = { trust -> StandInEngine(Tls.engine(TestKeys.phone, trust, client = false), trust).also { engine = it } })
    n.rig.run()
    assertEquals(1, n.phone.events.ready)
    var tried = 0
    n.phone.out.onWrite = {
      tried++
      throw java.io.IOException("gone")
    }
    engine!!.asksForWrap = true
    n.phone.session.onBytes(ByteArray(0), 0, 0)
    assertEquals("a healthy engine has no alert to send", 1, tried)
    assertEquals(listOf(TlsEnd.FAILED), n.phone.ends)
    assertEquals(listOf(CloseReason.TLS_FAILED), n.phone.events.closed)
  }

  @Test
  fun anAlertThatRunsOutOfMemoryDoesNotHideTheFailureItWasAbout() {
    val n = NormalRig(phonePins = MemoryPins(TestKeys.attacker.spkiHash()))
    var tried = 0
    n.phone.out.onWrite = {
      if (n.phone.trust.failure != null) {
        tried++
        throw OutOfMemoryError("secret")
      }
    }
    n.rig.run()
    assertEquals("the alert was tried", 1, tried)
    assertEquals(listOf(TlsEnd.FAILED), n.phone.ends)
    assertEquals(TlsFailure.PIN, n.phone.failureAtEnd)
    assertEquals("no alert came", listOf(TlsEnd.TRUNCATED), n.watch.ends)
  }
}

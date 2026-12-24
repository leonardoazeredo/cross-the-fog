package codes.madera.crossfog.link

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class PairingTest {
  private fun done(p: PairRig) = p.rig.run()

  @Test
  fun theProofIsHmacSha256OfTheLabelAndBothKeyHashesKeyedWithTheCode() {
    // The expected value comes from Python's hmac module, not from this code.
    val proof = Pairing.proof(ByteArray(16) { (it + 1).toByte() }, ByteArray(32) { 0xaa.toByte() }, ByteArray(32) { 0xbb.toByte() })
    assertEquals("420c5f182eac0c0cac796e244115a8ebf54d078113a2f270a6443caf606c8f0e", Pairing.hex(proof))
  }

  @Test
  fun aRightCodePairsBothEndsAndSpendsTheCode() {
    val p = PairRig()
    done(p)
    assertArrayEquals(TestKeys.phone.spkiHash(), p.watchPins.get())
    assertArrayEquals(TestKeys.watch.spkiHash(), p.phonePins.get())
    assertEquals(CloseReason.PAIRING_COMPLETE, p.phone.events.closed.single())
  }

  @Test
  fun aReusedQrIsRefusedWithCodeUsedAndPinsStayAsTheyWere() {
    val first = PairRig()
    done(first)
    val again = PairRig(clock = first.clock, offer = first.offer, qr = first.qr, watchPins = MemoryPins(), phonePins = MemoryPins())
    done(again)
    assertEquals(PairRejection.CODE_USED, again.phoneEndpoint.rejection)
    assertNull(again.watchPins.get())
    assertNull(again.phonePins.get())
    assertEquals(CloseReason.PAIRING_REFUSED, again.phone.events.closed.single())
  }

  @Test
  fun aWrongCodeIsRefusedAndNeitherEndPins() {
    val clock = FakeClock()
    val offer = PairingOffer(clock, LinkConfig())
    val bad = QrPayload(TestKeys.watch.spkiHash(), ByteArray(16) { 7 }, "rfcomm")
    val p = PairRig(clock = clock, offer = offer, qr = bad)
    done(p)
    assertEquals(PairRejection.WRONG_CODE, p.phoneEndpoint.rejection)
    assertNull(p.watchPins.get())
    assertNull(p.phonePins.get())
  }

  @Test
  fun theFourthTryAfterThreeWrongIsRefusedEvenWithTheRightCode() {
    val clock = FakeClock()
    val offer = PairingOffer(clock, LinkConfig())
    val good = offer.payload(TestKeys.watch.spkiHash(), "rfcomm")
    val bad = QrPayload(TestKeys.watch.spkiHash(), ByteArray(16) { 7 }, "rfcomm")
    repeat(3) {
      val p = PairRig(clock = clock, offer = offer, qr = bad)
      done(p)
      assertEquals(PairRejection.WRONG_CODE, p.phoneEndpoint.rejection)
    }
    val last = PairRig(clock = clock, offer = offer, qr = good)
    done(last)
    assertEquals(PairRejection.TOO_MANY_TRIES, last.phoneEndpoint.rejection)
    assertNull(last.watchPins.get())
    assertNull(last.phonePins.get())
    assertEquals(false, offer.isOpen)
  }

  @Test
  fun theCountSurvivesConnectionsNotJustOneSession() {
    val clock = FakeClock()
    val offer = PairingOffer(clock, LinkConfig())
    val bad = QrPayload(TestKeys.watch.spkiHash(), ByteArray(16) { 9 }, "rfcomm")
    assertEquals(PairRejection.WRONG_CODE, offer.attempt("0".repeat(64), TestKeys.watch.spkiHash(), TestKeys.phone.spkiHash()))
    assertEquals(PairRejection.WRONG_CODE, offer.attempt("0".repeat(64), TestKeys.watch.spkiHash(), TestKeys.phone.spkiHash()))
    val p = PairRig(clock = clock, offer = offer, qr = bad)
    done(p)
    assertEquals(PairRejection.WRONG_CODE, p.phoneEndpoint.rejection)
    assertEquals(PairRejection.TOO_MANY_TRIES, offer.attempt("0".repeat(64), TestKeys.watch.spkiHash(), TestKeys.phone.spkiHash()))
  }

  @Test
  fun aProofMadeForOtherKeysFailsEvenWithTheRightCode() {
    val clock = FakeClock()
    val offer = PairingOffer(clock, LinkConfig())
    val qr = offer.payload(TestKeys.watch.spkiHash(), "rfcomm")
    val stolen = Pairing.hex(Pairing.proof(qr.code(), TestKeys.watch.spkiHash(), TestKeys.attacker.spkiHash()))
    assertEquals(PairRejection.WRONG_CODE, offer.attempt(stolen, TestKeys.watch.spkiHash(), TestKeys.phone.spkiHash()))
    val other = Pairing.hex(Pairing.proof(qr.code(), TestKeys.attacker.spkiHash(), TestKeys.phone.spkiHash()))
    assertEquals(PairRejection.WRONG_CODE, offer.attempt(other, TestKeys.watch.spkiHash(), TestKeys.phone.spkiHash()))
  }

  @Test
  fun theCodeExpiresOnTheInjectedClock() {
    val clock = FakeClock()
    val config = LinkConfig()
    val offer = PairingOffer(clock, config)
    val qr = offer.payload(TestKeys.watch.spkiHash(), "rfcomm")
    clock.now = config.pairingWindowMs
    val p = PairRig(clock = clock, offer = offer, qr = qr)
    done(p)
    assertEquals(PairRejection.EXPIRED, p.phoneEndpoint.rejection)
    assertNull(p.watchPins.get())
  }

  @Test
  fun aPhoneThatTrustsAnotherKeyThanTheWatchShowsNeverGetsPastTls() {
    val p = PairRig(phoneTrustExpects = TestKeys.attacker.spkiHash())
    done(p)
    assertEquals(false, p.phone.secured)
    assertEquals(0, p.watch.plainBytes)
    assertNull(p.watch.endpoint)
    assertNull(p.watchPins.get())
    assertNull(p.phonePins.get())
  }

  @Test
  fun aRelayThatTerminatesTlsWithItsOwnKeyIsRefusedByThePhoneAndStoresNothing() {
    // The phone reaches the attacker instead of the watch: the attacker shows its own key, not the one in the QR.
    val clock = FakeClock()
    val offer = PairingOffer(clock, LinkConfig())
    val qr = offer.payload(TestKeys.watch.spkiHash(), "rfcomm")
    val p = PairRig(clock = clock, offer = offer, watchId = TestKeys.attacker, qr = qr, phoneTrustExpects = TestKeys.watch.spkiHash())
    done(p)
    assertEquals(false, p.phone.secured)
    assertEquals(TlsFailure.PIN, p.phone.session.failure)
    assertNull(p.phonePins.get())
    assertNull(p.watchPins.get())
    assertTrue(offer.isOpen)
  }

  @Test
  fun aPureByteRelayStillPairsAndSeesOnlyCiphertext() {
    val p = PairRig()
    val seen = mutableListOf<ByteArray>()
    p.rig.toServer = { seen += it; it }
    p.rig.toClient = { seen += it; it }
    done(p)
    assertEquals(CloseReason.PAIRING_COMPLETE, p.phone.events.closed.single())
    val code = String(p.qr.code(), Charsets.ISO_8859_1)
    val everything = String(seen.fold(ByteArray(0)) { a, b -> a + b }, Charsets.ISO_8859_1)
    assertTrue(!everything.contains(code))
    assertTrue(!everything.contains("pairRequest"))
  }

  @Test
  fun aLeakedQrUsedFirstByAnAttackerMakesTheRealPhoneGetCodeUsed() {
    val clock = FakeClock()
    val offer = PairingOffer(clock, LinkConfig())
    val qr = offer.payload(TestKeys.watch.spkiHash(), "rfcomm")
    val attackerSide = PairRig(clock = clock, offer = offer, qr = qr, phoneId = TestKeys.attacker)
    done(attackerSide)
    assertArrayEquals(TestKeys.attacker.spkiHash(), attackerSide.watchPins.get())
    val real = PairRig(clock = clock, offer = offer, qr = qr, watchPins = MemoryPins(), phonePins = MemoryPins())
    done(real)
    assertEquals(PairRejection.CODE_USED, real.phoneEndpoint.rejection)
  }

  @Test
  fun pairingMessagesAreRefusedInANormalSession() {
    val n = NormalRig()
    n.rig.run()
    val watch = n.watch.endpoint!!
    watch.feed(PairAccepted)
    assertEquals(CloseReason.UNEXPECTED_MESSAGE, n.watch.events.closed.single())
  }

  @Test
  fun normalMessagesAreRefusedInAPairingSession() {
    val clock = FakeClock()
    val solo = Solo(clock = clock)
    val ends = RecordingEvents()
    val watch = WatchPairingEndpoint(MemoryStream(), clock, ends, LinkConfig(), PairingOffer(clock, LinkConfig()), TestKeys.watch.spkiHash(), { TestKeys.phone.spkiHash() }, MemoryPins())
    watch.open()
    watch.feed(Hello(listOf(1)), route(ROUTE_A))
    assertEquals(listOf(CloseReason.UNEXPECTED_MESSAGE), ends.closed)
    assertNotNull(solo)
  }

  @Test
  fun aLargerFrameInAPairingSessionClosesItBeforeTheBodyIsRead() {
    val clock = FakeClock()
    val ends = RecordingEvents()
    val watch = WatchPairingEndpoint(MemoryStream(), clock, ends, LinkConfig(), PairingOffer(clock, LinkConfig()), TestKeys.watch.spkiHash(), { TestKeys.phone.spkiHash() }, MemoryPins())
    watch.open()
    val prefix = byteArrayOf(0, 0, ((Pairing.MAX_FRAME_BYTES + 1) shr 8).toByte(), ((Pairing.MAX_FRAME_BYTES + 1) and 255).toByte())
    watch.onBytes(prefix, 0, 4)
    assertEquals(listOf(CloseReason.BAD_FRAME), ends.closed)
  }

  @Test
  fun theCodeAndProofNeverShowInToString() {
    val offer = PairingOffer(FakeClock(), LinkConfig())
    val qr = offer.payload(TestKeys.watch.spkiHash(), "rfcomm")
    assertEquals("QrPayload", qr.toString())
    assertEquals("PairRequest", PairRequest("a".repeat(64)).toString())
  }

  @Test
  fun theQrRoundTripsAndStaysWithinTheScreenBudget() {
    val offer = PairingOffer(FakeClock(), LinkConfig())
    for (hint in listOf("rfcomm", "tcp:192.168.100.200:65535")) {
      val qr = offer.payload(TestKeys.watch.spkiHash(), hint)
      val text = qr.encode()
      assertTrue(text.length <= QrPayload.MAX_CHARS)
      val back = QrPayload.parse(text)!!
      assertArrayEquals(qr.watchHash, back.watchHash)
      assertArrayEquals(qr.code(), back.code())
      assertEquals(hint, back.hint)
    }
  }

  @Test
  fun aMalformedQrIsRefused() {
    val offer = PairingOffer(FakeClock(), LinkConfig())
    val good = offer.payload(TestKeys.watch.spkiHash(), "rfcomm").encode()
    val parts = good.split(":")
    for (bad in listOf(
      "", good.replace("crossfog:1", "crossfog:2"), good + ":extra", good.dropLast(7) + ":", good.substring(0, 11) + "!" + good.substring(12),
      good.replace(parts[2], parts[2].dropLast(1) + "B"), good.replace("rfcomm", "RFCOMM"), "x".repeat(111),
    )) {
      assertNull(bad, QrPayload.parse(bad))
    }
  }

  @Test
  fun aRetryAfterTheWindowStillSaysExpiredAndTheCodeIsGone() {
    val clock = FakeClock()
    val config = LinkConfig()
    val offer = PairingOffer(clock, config)
    val hash = TestKeys.watch.spkiHash()
    offer.payload(hash, "rfcomm")
    clock.now = config.pairingWindowMs
    assertEquals(PairRejection.EXPIRED, offer.attempt("0".repeat(64), hash, TestKeys.phone.spkiHash()))
    assertEquals(PairRejection.EXPIRED, offer.attempt("0".repeat(64), hash, TestKeys.phone.spkiHash()))
    assertThrows(IllegalStateException::class.java) { offer.payload(hash, "rfcomm") }
  }

  @Test
  fun theOfferIsOpenUpToButNotAtTheEndOfTheWindow() {
    val clock = FakeClock()
    val config = LinkConfig()
    val offer = PairingOffer(clock, config)
    clock.now = config.pairingWindowMs - 1
    assertTrue(offer.isOpen)
    clock.now = config.pairingWindowMs
    assertEquals(false, offer.isOpen)
  }

  @Test
  fun aWrongLengthOrSpareBitInTheQrIsRefusedNotCrashed() {
    val offer = PairingOffer(FakeClock(), LinkConfig())
    val good = offer.payload(TestKeys.watch.spkiHash(), "rfcomm").encode()
    val (head, hash, code, hint) = good.removePrefix("crossfog:1:").split(":").let { listOf("crossfog:1:", it[0], it[1], it[2]) }
    fun make(h: String, c: String) = "$head$h:$c:$hint"
    assertNull(QrPayload.parse(make(hash.dropLast(1), code)))
    assertNull(QrPayload.parse(make(hash + "A", code)))
    assertNull(QrPayload.parse(make(hash, code.dropLast(1))))
    assertNull(QrPayload.parse(make(hash, code + "A")))
    // the code's last character carries 4 spare bits, the hash's 2
    val alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"
    val bad = alphabet[(alphabet.indexOf(code.last()) or 8)]
    assertNull(QrPayload.parse(make(hash, code.dropLast(1) + bad)))
  }

  @Test
  fun theQrParserReturnsNullForHugeInput() {
    assertNull(QrPayload.parse("crossfog:1:" + "A".repeat(2_000_000)))
  }

  @Test
  fun theWatchSaysDoneOnlyAfterItsPinIsStored() {
    val watchPins = MemoryPins(TestKeys.phone.spkiHash())
    watchPins.failPut = true
    val phonePins = MemoryPins(TestKeys.watch.spkiHash())
    val p = PairRig(watchPins = watchPins, phonePins = phonePins)
    p.rig.run()
    assertEquals(listOf(CloseReason.STORE_FAILED), p.watch.events.closed)
    assertEquals(0, phonePins.puts)
    assertEquals(CloseReason.PEER_CLOSED, p.phone.events.closed.single())
    assertArrayEquals(TestKeys.watch.spkiHash(), phonePins.get())
  }

  @Test
  fun aPhoneWhoseStoreFailsReportsItAndDoesNotClaimThePairing() {
    val watchPins = MemoryPins()
    val phonePins = MemoryPins()
    phonePins.failPut = true
    val p = PairRig(watchPins = watchPins, phonePins = phonePins)
    p.rig.run()
    assertEquals(listOf(CloseReason.STORE_FAILED), p.phone.events.closed)
    assertNull(phonePins.get())
  }

  @Test
  fun aLargerFrameInThePhonesPairingSessionClosesItToo() {
    val clock = FakeClock()
    val ends = RecordingEvents()
    val qr = PairingOffer(clock, LinkConfig()).payload(TestKeys.watch.spkiHash(), "rfcomm")
    val phone = PhonePairingEndpoint(MemoryStream(), clock, ends, LinkConfig(), qr, TestKeys.phone.spkiHash(), MemoryPins())
    phone.open()
    phone.onBytes(byteArrayOf(0, 0, 2, 1), 0, 4)
    assertEquals(listOf(CloseReason.BAD_FRAME), ends.closed)
  }

  @Test
  fun aPeerThatSaysHelloAndNothingElseIsDroppedByTheWatch() {
    val clock = FakeClock()
    val config = LinkConfig()
    val ends = RecordingEvents()
    val watch = WatchPairingEndpoint(MemoryStream(), clock, ends, config, PairingOffer(clock, config), TestKeys.watch.spkiHash(), { TestKeys.phone.spkiHash() }, MemoryPins())
    watch.open()
    watch.feed(Hello(listOf(1)))
    assertEquals(config.confirmTimeoutMs, watch.nextDeadline())
    clock.now = config.confirmTimeoutMs
    watch.tick()
    assertEquals(listOf(CloseReason.TIMEOUT), ends.closed)
  }

  private fun watchEndpoint(pins: MemoryPins, offer: PairingOffer, ends: RecordingEvents, clock: FakeClock): WatchPairingEndpoint =
    WatchPairingEndpoint(MemoryStream(), clock, ends, LinkConfig(), offer, TestKeys.watch.spkiHash(), { TestKeys.phone.spkiHash() }, pins)

  @Test
  fun aPhoneThatIsToldDoneBeforeItWasAcceptedStoresNothing() {
    val clock = FakeClock()
    val ends = RecordingEvents()
    val pins = MemoryPins()
    val qr = PairingOffer(clock, LinkConfig()).payload(TestKeys.watch.spkiHash(), "rfcomm")
    val phone = PhonePairingEndpoint(MemoryStream(), clock, ends, LinkConfig(), qr, TestKeys.phone.spkiHash(), pins)
    phone.open()
    phone.feed(Hello(listOf(1)), PairDone)
    assertEquals(listOf(CloseReason.UNEXPECTED_MESSAGE), ends.closed)
    assertEquals(0, pins.puts)
  }

  @Test
  fun aWatchThatIsToldToConfirmBeforeItAcceptedStoresNothing() {
    val clock = FakeClock()
    val ends = RecordingEvents()
    val pins = MemoryPins()
    val watch = watchEndpoint(pins, PairingOffer(clock, LinkConfig()), ends, clock)
    watch.open()
    watch.feed(Hello(listOf(1)), PairConfirm)
    assertEquals(listOf(CloseReason.UNEXPECTED_MESSAGE), ends.closed)
    assertEquals(0, pins.puts)
  }

  @Test
  fun aSecondRequestAfterAcceptanceIsOutOfTurn() {
    val clock = FakeClock()
    val ends = RecordingEvents()
    val pins = MemoryPins()
    val offer = PairingOffer(clock, LinkConfig())
    val qr = offer.payload(TestKeys.watch.spkiHash(), "rfcomm")
    val proof = Pairing.hex(Pairing.proof(qr.code(), TestKeys.watch.spkiHash(), TestKeys.phone.spkiHash()))
    val watch = watchEndpoint(pins, offer, ends, clock)
    watch.open()
    watch.feed(Hello(listOf(1)), PairRequest(proof), PairRequest(proof))
    assertEquals(listOf(CloseReason.UNEXPECTED_MESSAGE), ends.closed)
    assertEquals(0, pins.puts)
  }

  @Test
  fun theCodeIsGoneOnceItWasSpent() {
    val p = PairRig()
    p.rig.run()
    assertThrows(IllegalStateException::class.java) { p.offer.payload(TestKeys.watch.spkiHash(), "rfcomm") }
  }

  @Test
  fun aWakeAfterTheRequestWasSentDoesNotSendItAgain() {
    val clock = FakeClock()
    val stream = MemoryStream()
    val qr = PairingOffer(clock, LinkConfig()).payload(TestKeys.watch.spkiHash(), "rfcomm")
    val phone = PhonePairingEndpoint(stream, clock, RecordingEvents(), LinkConfig(), qr, TestKeys.phone.spkiHash(), MemoryPins())
    phone.open()
    phone.feed(Hello(listOf(1)))
    phone.wake()
    assertEquals(1, stream.takeMessages().count { it is PairRequest })
  }

  @Test
  fun aSpentCodeStillSaysCodeUsedAfterTheWindow() {
    val clock = FakeClock()
    val config = LinkConfig()
    val offer = PairingOffer(clock, config)
    val qr = offer.payload(TestKeys.watch.spkiHash(), "rfcomm")
    val w = TestKeys.watch.spkiHash()
    val p = TestKeys.phone.spkiHash()
    val proof = Pairing.hex(Pairing.proof(qr.code(), w, p))
    assertNull(offer.attempt(proof, w, p))
    clock.now = config.pairingWindowMs
    assertEquals(PairRejection.CODE_USED, offer.attempt(proof, w, p))
  }

  @Test
  fun theQrPrefixIsMatchedExactly() {
    val good = PairingOffer(FakeClock(), LinkConfig()).payload(TestKeys.watch.spkiHash(), "rfcomm").encode()
    assertNull(QrPayload.parse(good.replaceFirst("crossfog", "CROSSFOG")))
  }

  @Test
  fun aWakeDoesNotPushTheWatchsWaitForTheRequestOut() {
    val clock = FakeClock()
    val config = LinkConfig()
    val ends = RecordingEvents()
    val watch = watchEndpoint(MemoryPins(), PairingOffer(clock, config), ends, clock)
    watch.open()
    watch.feed(Hello(listOf(1)))
    clock.now = config.confirmTimeoutMs - 1
    watch.wake()
    clock.now = config.confirmTimeoutMs
    watch.tick()
    assertEquals(listOf(CloseReason.TIMEOUT), ends.closed)
  }

  @Test
  fun theWaitForTheConfirmationStartsWhenTheRequestWasAccepted() {
    val clock = FakeClock()
    val config = LinkConfig()
    val offer = PairingOffer(clock, config)
    val qr = offer.payload(TestKeys.watch.spkiHash(), "rfcomm")
    val proof = Pairing.hex(Pairing.proof(qr.code(), TestKeys.watch.spkiHash(), TestKeys.phone.spkiHash()))
    val watch = watchEndpoint(MemoryPins(), offer, RecordingEvents(), clock)
    watch.open()
    watch.feed(Hello(listOf(1)))
    clock.now = config.confirmTimeoutMs - 1
    watch.feed(PairRequest(proof))
    assertEquals(clock.now + config.confirmTimeoutMs, watch.nextDeadline())
  }

  @Test
  fun aProofOffInOneDigitIsWrongWhicheverDigit() {
    val w = TestKeys.watch.spkiHash()
    val p = TestKeys.phone.spkiHash()
    for (i in listOf(0, 7, 8, 31, 63)) {
      val offer = PairingOffer(FakeClock(), LinkConfig())
      val right = Pairing.hex(Pairing.proof(offer.payload(w, "rfcomm").code(), w, p))
      val flipped = right.substring(0, i) + (if (right[i] == '0') '1' else '0') + right.substring(i + 1)
      assertEquals("digit $i", PairRejection.WRONG_CODE, offer.attempt(flipped, w, p))
    }
  }

  /**
   * A pairing whose connection is lost while the watch, the TLS server, is not secured yet. [cut] arms
   * the rig's filters; the same offer, QR, clock and pin stores must then pair.
   */
  private fun cutInsideTheHandshake(phoneReason: CloseReason, cut: (Rig) -> Unit) {
    val clock = FakeClock()
    val config = LinkConfig()
    val offer = PairingOffer(clock, config)
    val qr = offer.payload(TestKeys.watch.spkiHash(), "tcp:192.168.1.5:4242")
    val watchPins = MemoryPins()
    val phonePins = MemoryPins()

    fun attempt(filters: (Rig) -> Unit): Pair<InfoEvents, InfoEvents> {
      val watchOut = QueueStream()
      val phoneOut = QueueStream()
      val watchEvents = InfoEvents()
      val phoneEvents = InfoEvents()
      val watch = Sessions.pairingWatch(watchOut, TestKeys.watch, offer, watchPins, clock, config, watchEvents)
      val phone = Sessions.pairingPhone(phoneOut, TestKeys.phone, qr, phonePins, clock, config, phoneEvents)
      val rig = Rig(BuiltSide(watch, watchOut), BuiltSide(phone, phoneOut))
      filters(rig)
      rig.run()
      return watchEvents to phoneEvents
    }

    val (watch, phone) = attempt(cut)
    assertEquals(listOf(CloseReason.TLS_FAILED), watch.infos.map { it.reason })
    assertEquals(listOf(phoneReason), phone.infos.map { it.reason })
    assertEquals(0, watch.ready)
    assertEquals(0, watchPins.puts)
    assertEquals(0, phonePins.puts)
    assertTrue(offer.isOpen)

    val (watchAgain, phoneAgain) = attempt {}
    assertEquals(listOf(CloseReason.PAIRING_COMPLETE), watchAgain.infos.map { it.reason })
    assertEquals(listOf(CloseReason.PAIRING_COMPLETE), phoneAgain.infos.map { it.reason })
    assertArrayEquals(TestKeys.phone.spkiHash(), watchPins.get())
    assertArrayEquals(TestKeys.watch.spkiHash(), phonePins.get())
  }

  @Test
  fun aCutBeforeThePhoneHearsTheWatchStoresNothingAndTheSameQrStillPairs() =
    cutInsideTheHandshake(CloseReason.TLS_FAILED) { rig ->
      rig.toClient = {
        rig.cut()
        it
      }
    }

  @Test
  fun aCutOnThePhonesLastHandshakeFlightStoresNothingAndTheSameQrStillPairs() =
    // The phone, the TLS client, has finished its own half by then, and no alert says that the watch refused it.
    cutInsideTheHandshake(CloseReason.TLS_TRUNCATED) { rig ->
      var watchSpoke = false
      rig.toClient = {
        watchSpoke = true
        it
      }
      rig.toServer = {
        if (watchSpoke) rig.cut()
        it
      }
    }
}

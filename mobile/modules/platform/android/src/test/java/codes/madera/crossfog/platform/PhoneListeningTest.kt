package codes.madera.crossfog.platform

import codes.madera.crossfog.link.ActivityOffer
import codes.madera.crossfog.link.CloseReason
import codes.madera.crossfog.link.Identity
import codes.madera.crossfog.link.PhoneService
import codes.madera.crossfog.link.spkiHash
import java.io.File
import java.io.IOException
import java.net.BindException
import java.security.KeyStoreException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeFalse
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

private const val ROUTE = "0b6b7a6e-4a53-4d6e-9a53-1f3f1d3a0001"
private const val WALK = "0b6b7a6e-4a53-4d6e-9a53-1f3f1d3a0003"
private const val WALK_B = "0b6b7a6e-4a53-4d6e-9a53-1f3f1d3a0004"

// Written out, so that a test fails when one of the two limits changes.
private const val SECOND = 1_000L
private const val TEN_SECONDS = 10_000L

/** When the phone listens. [after] checks what [ListeningEnd.close] does, so every test is also one of a stop. */
class PhoneListeningTest {
  @get:Rule val tmp: TemporaryFolder = TemporaryFolder()

  private lateinit var phone: ListeningEnd
  private val listening get() = phone.listening
  private val pinFile get() = File(tmp.root, "phone/link/${StoredNames.LINK_PIN_FILE}")

  @Before
  fun before() {
    phone = ListeningEnd(File(tmp.root, "phone"))
  }

  @After
  fun after() = phone.close()

  /** A route and a wake that must reach [stores] in the session that is open. */
  private fun assertStillServed(stores: WatchStores) {
    phone.queue(ROUTE)
    listening.wake()
    phone.event("routeSaved", ROUTE)
    assertEquals(listOf(ROUTE), stores.saved.toList())
  }

  /** What the last lines are once the worker is at rest. */
  private fun assertSaid(vararg lines: String) {
    phone.settle()
    assertEquals(lines.toList(), phone.said())
  }

  /** The session of the first watch is over on the phone. What the watch hears of a cut is a matter of luck. */
  private fun assertCut(watch: WatchEnd, phone: ListeningEnd = this.phone) {
    eventually("the end of the phone's session") { phone.accepted.first().isClosed }
    val reason = watch.reasonWithThePhoneGone()
    assertTrue("$reason", reason in listOf(CloseReason.TLS_TRUNCATED, CloseReason.PEER_CLOSED, CloseReason.LOCAL))
  }

  // What the page is told after a look that failed.

  private fun failingLook(call: () -> Unit) {
    val caller = Thread.currentThread()
    // Only for the caller: the worker's own look, which the call asks for, has to work.
    phone.onKeyLook = { if (Thread.currentThread() === caller) throw KeyStoreException("busy") }
    try {
      call()
    } finally {
      phone.onKeyLook = {}
    }
  }

  @Test
  fun aPageToldNotPairedByAFailedStatusHearsOfTheWatchOnceALookWorks() {
    phone.listen()
    phone.pairedSaid.clear()
    failingLook { assertFalse(phone.link.state.status().paired) }
    phone.settle()
    assertEquals(listOf(true), phone.pairedSaid.toList())
    phone.advance(TEN_SECONDS)
    listening.pairingMayHaveChanged()
    phone.settle()
    assertEquals("once", listOf(true), phone.pairedSaid.toList())
  }

  /** The other half: the pairing's own announcement could not be read, so the page still has what it had before. */
  @Test
  fun aPairingThatCouldNotBeAnnouncedIsToldOnceALookWorks() {
    listening.cameToFront()
    phone.settle()
    phone.onKeyLook = { throw KeyStoreException("busy") }
    phone.pair()
    phone.settle()
    repeat(2) {
      phone.advance(TEN_SECONDS)
      phone.settle()
    }
    assertEquals("nothing while it cannot tell", emptyList<Boolean>(), phone.pairedSaid.toList())
    phone.onKeyLook = {}
    phone.advance(TEN_SECONDS)
    phone.settle()
    assertEquals(listOf(true), phone.pairedSaid.toList())
    phone.advance(TEN_SECONDS)
    listening.pairingMayHaveChanged()
    phone.settle()
    assertEquals("once", listOf(true), phone.pairedSaid.toList())
  }

  @Test
  fun aPageThatCannotBeToldHoldsNoListeningUp() {
    phone.link.pins.put(PairingKeys.watch.spkiHash())
    failingLook { phone.link.state.status() }
    phone.onSayStatus = { throw IllegalStateException("torn down") }
    phone.addressIs(HOME)
    listening.cameToFront()
    assertSaid("IllegalStateException", "on")
  }

  // The three conditions.

  @Test
  fun itListensOnceAllThreeHoldInWhateverOrderTheyCome() {
    val conditions = mapOf<String, ListeningEnd.() -> Unit>(
      "in front" to { listening.cameToFront() },
      "paired" to { pair() },
      "on Wi-Fi" to { addressIs(HOME) },
    )
    for (first in conditions.keys) for (second in conditions.keys - first) {
      val order = listOf(first, second) + (conditions.keys - first - second)
      ListeningEnd(tmp.newFolder()).use { phone ->
        for (name in order) {
          assertEquals("it listens before it is $name, of $order", 0, phone.opens.size)
          conditions.getValue(name)(phone)
          phone.settle()
        }
        assertEquals("$order", listOf(HOME to PhoneService.PORT), phone.opens.toList())
        phone.servedWatch(WALK)
      }
    }
  }

  /** A Keystore that cannot be reached says the same on Android 10 and 11, so this is looked at again like a failure. */
  @Test
  fun aPinWhoseKeyReadsAsGoneStaysAndIsLookedAtAgainWithNoNewTrigger() {
    phone.hasKey = false
    phone.link.pins.put(PairingKeys.watch.spkiHash())
    phone.addressIs(HOME)
    listening.cameToFront()
    assertSaid("UnrecoverableKeyException")
    assertTrue("only the status clears it", pinFile.exists())
    phone.hasKey = true
    phone.advance(TEN_SECONDS)
    assertSaid("UnrecoverableKeyException", "on")
  }

  /** Each line is said once, however often it is looked at. */
  @Test
  fun theLogSaysWhyNothingListensAndGivesTheFirstReasonThatFits() {
    listening.cameToFront()
    assertSaid("off, not paired")
    phone.link.state.announce()
    phone.addressIs(HOME)
    phone.addressIs(null)
    assertSaid("off, not paired")
    phone.pair()
    assertSaid("off, not paired", "off, no Wi-Fi")
    phone.addressIs(HOME)
    assertSaid("off, not paired", "off, no Wi-Fi", "on")
    phone.link.state.unpair()
    assertSaid("off, not paired", "off, no Wi-Fi", "on", "off, not paired")
    listening.left()
    assertSaid("off, not paired", "off, no Wi-Fi", "on", "off, not paired", "off, left")
    listening.cameToFront()
    assertSaid("off, not paired", "off, no Wi-Fi", "on", "off, not paired", "off, left", "off, not paired")
  }

  @Test
  fun nothingIsDoneOrSaidBeforeTheAppComesToTheFront() {
    phone.pair()
    phone.addressIs(HOME)
    listening.left()
    listening.wake()
    assertEquals(0, phone.workers.size)
    assertSaid()
  }

  // In front.

  @Test
  fun leavingAndComingBackWithinASecondKeepsTheListenerAndItsSession() {
    phone.listen()
    val stores = WatchStores()
    phone.servedWatch(WALK, stores)
    listening.left()
    phone.advance(SECOND - 1)
    phone.settle()
    assertEquals(1, phone.open().size)
    listening.cameToFront()
    phone.advance(SECOND)
    assertSaid("on")
    assertStillServed(stores)
    assertEquals(1, phone.servers.size)
  }

  @Test
  fun aSecondAfterTheAppHasLeftNothingAcceptsAndItsSessionEnds() {
    phone.listen()
    val watch = phone.servedWatch(WALK)
    listening.left()
    phone.advance(SECOND - 1)
    phone.settle()
    assertEquals(1, phone.open().size)
    phone.advance(1)
    assertSaid("on", "off, left")
    assertEquals(0, phone.open().size)
    assertEquals(CloseReason.PEER_CLOSED, watch.reason())
    eventually("the end of the worker") { phone.workers.none { it.isAlive } }
    listening.cameToFront()
    assertSaid("on", "off, left", "on")
  }

  /** The second counts from the call and not from the worker's look, which can come late. */
  @Test
  fun aLeaveWhoseSecondIsOverEndsTheListenerAlsoWhenTheAppIsBackBeforeTheWorkerLooks() {
    phone.listen()
    val go = phone.holdALook()
    listening.left()
    phone.advance(SECOND)
    listening.cameToFront()
    go.countDown()
    assertSaid("on", "on")
    assertEquals(2, phone.servers.size)
  }

  @Test
  fun aSecondCallThatTheAppHasLeftDoesNotMoveTheSecond() {
    phone.listen()
    listening.left()
    phone.advance(SECOND - 1)
    listening.left()
    phone.advance(1)
    assertSaid("on", "off, left")
  }

  /** The listener that runs may go on for that second, but none starts. */
  @Test
  fun aChangeInTheSecondAfterTheAppHasLeftEndsTheListenerAndStartsNone() {
    phone.listen()
    listening.left()
    phone.addressIs(WORK)
    assertSaid("on", "off, left")
    assertEquals(listOf(HOME), phone.opens.map { it.first })
    listening.cameToFront()
    assertSaid("on", "off, left", "on")
    assertEquals(listOf(HOME, WORK), phone.opens.map { it.first })
  }

  // The address.

  @Test
  fun aChangedAddressEndsTheListenerAndTheNextOneIsOnTheNewOne() {
    phone.listen()
    val watch = phone.servedWatch(WALK)
    phone.addressIs(WORK)
    assertSaid("on", "on")
    assertEquals(listOf(HOME, WORK), phone.opens.map { it.first })
    assertEquals(CloseReason.PEER_CLOSED, watch.reason())
    phone.servedWatch(WALK_B)
    assertEquals(listOf(HOME, WORK), phone.announcements.map { it.address })
  }

  @Test
  fun theSameAddressOnAnotherNetworkEndsTheListenerToo() {
    phone.listen()
    val watch = phone.servedWatch(WALK)
    phone.sameAddressElsewhere()
    assertSaid("on", "on")
    assertEquals(listOf(HOME, HOME), phone.opens.map { it.first })
    assertEquals(CloseReason.PEER_CLOSED, watch.reason())
  }

  @Test
  fun theSameAddressAgainIsNoNews() {
    phone.listen()
    phone.addressIs(HOME)
    assertSaid("on")
    assertEquals(1, phone.servers.size)
  }

  @Test
  fun anAddressThatIsGoneEndsTheListener() {
    phone.listen()
    phone.addressIs(null)
    assertSaid("on", "off, no Wi-Fi")
    assertEquals(0, phone.open().size)
  }

  @Test
  fun anAddressThatWasGoneBeforeTheWorkerLooksEndsTheListenerAsWell() {
    phone.listen()
    val go = phone.holdALook()
    phone.addressIs(null)
    phone.addressIs(HOME)
    go.countDown()
    assertSaid("on", "on")
    assertEquals(2, phone.servers.size)
  }

  // The watching of Wi-Fi. ListeningEnd looks that there are never two, and that each ends after the listener.

  @Test
  fun wiFiIsWatchedOnlyWhileAWatchIsPaired() {
    phone.addressIs(HOME)
    listening.cameToFront()
    assertSaid("off, not paired")
    assertEquals(0, phone.watchings.size)
    phone.pair()
    assertSaid("off, not paired", "on")
    assertTrue(phone.watchings.single().isOpen)
    phone.link.state.unpair()
    assertSaid("off, not paired", "on", "off, not paired")
    assertFalse(phone.watchings.single().isOpen)
  }

  @Test
  fun anAddressThatComesAfterTheStartOfTheWatchingIsListenedOn() {
    phone.onWatch = {}
    phone.addressIs(HOME)
    phone.pair()
    listening.cameToFront()
    assertSaid("off, no Wi-Fi")
    phone.watchings.single().tell()
    assertSaid("off, no Wi-Fi", "on")
    assertEquals(1, phone.watchings.size)
  }

  @Test
  fun leavingEndsTheWatchingOnceTheSecondIsOverAndNotForAnActivityThatIsMadeAgain() {
    phone.listen()
    listening.left()
    phone.advance(SECOND - 1)
    phone.settle()
    listening.cameToFront()
    phone.settle()
    assertTrue(phone.watchings.single().isOpen)
    listening.left()
    phone.advance(SECOND)
    phone.settle()
    assertFalse(phone.watchings.single().isOpen)
  }

  /** With no listener there is nothing else that keeps the worker, and nobody but it ends the watching. */
  @Test
  fun leavingWithNoListenerEndsTheWatchingAndTheWorker() {
    phone.pair()
    listening.cameToFront()
    assertSaid("off, no Wi-Fi")
    listening.left()
    phone.settle()
    assertTrue("within the second", phone.watchings.single().isOpen)
    phone.advance(SECOND)
    eventually("the end of the worker") { phone.workers.none { it.isAlive } }
    assertFalse(phone.watchings.single().isOpen)
    assertSaid("off, no Wi-Fi", "off, left")
  }

  /** Both only end the listener, and look alike there. The network of a time away that was too long can be another one. */
  @Test
  fun aTimeAwayThatWasTooLongEndsTheWatchingAndAChangedAddressDoesNot() {
    phone.listen()
    phone.addressIs(WORK)
    phone.addressIs(null)
    phone.addressIs(HOME)
    phone.settle()
    assertEquals(1, phone.watchings.size)
    assertEquals(HOME, phone.opens.last().first)
    // The app is back before the worker looks, so only the note can tell it.
    val go = phone.holdALook()
    phone.onWatch = {}
    listening.left()
    phone.advance(SECOND)
    listening.cameToFront()
    go.countDown()
    phone.settle()
    assertEquals(listOf(false, true), phone.watchings.map { it.isOpen })
    assertEquals("nothing listens before the new one has said where", 0, phone.open().size)
    assertEquals("off, no Wi-Fi", phone.said().last())
    phone.watchings.last().tell()
    phone.settle()
    assertEquals("on", phone.said().last())
  }

  @Test
  fun whatAWatchingSaysAfterItsEndIsDropped() {
    phone.listen()
    val ended = phone.watchings.single()
    listening.left()
    phone.advance(SECOND)
    assertSaid("on", "off, left")
    phone.onWatch = {}
    listening.cameToFront()
    assertSaid("on", "off, left", "off, no Wi-Fi")
    phone.sameAddressElsewhere(ended)
    assertSaid("on", "off, left", "off, no Wi-Fi")
    assertEquals(1, phone.opens.size)
    phone.watchings.last().tell()
    assertSaid("on", "off, left", "off, no Wi-Fi", "on")
    // Nor does it end the listener that runs by now.
    phone.sameAddressElsewhere(ended)
    assertSaid("on", "off, left", "off, no Wi-Fi", "on")
    assertEquals(2, phone.opens.size)
  }

  @Test
  fun anUnpairWithALookThatThrowsEndsTheListenerAndNotTheWatching() {
    phone.listen()
    phone.onKeyLook = { throw KeyStoreException("busy") }
    listening.unpairAsked()
    assertSaid("on", "KeyStoreException")
    assertEquals(0, phone.open().size)
    assertTrue(phone.watchings.single().isOpen)
    phone.onKeyLook = {}
    phone.advance(TEN_SECONDS)
    assertSaid("on", "KeyStoreException", "on")
    assertEquals(1, phone.watchings.size)
  }

  @Test
  fun anEndOfTheWatchingThatThrowsHoldsNothingUp() {
    phone.listen()
    phone.onWatchingEnds = {
      phone.onWatchingEnds = {}
      throw IllegalArgumentException("not registered")
    }
    phone.link.state.unpair()
    assertSaid("on", "IllegalArgumentException", "off, not paired")
    phone.pair()
    assertSaid("on", "IllegalArgumentException", "off, not paired", "on")
  }

  // The port and the announcement.

  @Test
  fun aTakenPortGivesAnotherOneWhichTheAnnouncementCarries() {
    phone.onOpen = { port -> if (port == PhoneService.PORT) throw BindException("in use at 192.0.2.7") }
    phone.listen()
    assertEquals(listOf(HOME to PhoneService.PORT, HOME to 0), phone.opens.toList())
    assertSaid("port taken", "on")
    assertEquals(listOf(phone.open().single().localPort), phone.announcements.map { it.port })
  }

  /** The same class as for a port that is taken; that the port was not the reason shows in the second one. */
  @Test
  fun anAddressThatCannotBeBoundIsNoTakenPort() {
    phone.onOpen = { throw BindException("no 192.0.2.7 here") }
    phone.pair()
    phone.addressIs(HOME)
    listening.cameToFront()
    assertSaid("BindException")
  }

  @Test
  fun itIsAnnouncedOnceItIsOpenAndNoLongerThanItListens() {
    phone.onAnnounce = { assertEquals("listeners at the announcement", 1, phone.open().size) }
    phone.listen()
    val first = phone.announcements.single()
    assertTrue(first.isOut)
    assertEquals(phone.open().single().localPort, first.port)
    phone.addressIs(null)
    phone.settle()
    assertFalse(first.isOut)
  }

  @Test
  fun aRegistrationThatFailsIsLoggedAndItGoesOnListening() {
    phone.onAnnounce = {
      phone.onAnnounce = {}
      throw SecurityException("not for 192.0.2.7")
    }
    phone.listen()
    assertSaid("on", "SecurityException", "not announced")
    phone.servedWatch(WALK)
    phone.addressIs(WORK)
    phone.settle()
    // The way Android tells it: later and on a thread of its own.
    phone.announcements.single().onFailed()
    assertSaid("on", "SecurityException", "not announced", "on", "not announced")
    phone.servedWatch(WALK_B)
  }

  // Two never accept at once: ListeningEnd looks for a second one at each opening and each accept.

  /** The close can block, and until it has returned nothing else is opened. */
  @Test
  fun theNextStartWaitsForTheOldOnesClose() {
    phone.listen()
    val (closing, go) = phone.holdNext("the close") { phone.onCloseServer = it }
    phone.addressIs(WORK)
    closing.within("the close")
    // The worker is in that close, so it is nowhere else; that it closes itself is what the rig checks.
    assertEquals(1, phone.opens.size)
    assertFalse(phone.servers.single().isGone)
    go.countDown()
    phone.settle()
    assertEquals(2, phone.opens.size)
  }

  @Test
  fun aServerSocketWhoseCloseThrowsIsClosedAgainBeforeTheNextStart() {
    phone.listen()
    phone.onCloseServer = {
      phone.onCloseServer = {}
      throw IOException("cannot close 192.0.2.7")
    }
    phone.addressIs(WORK)
    phone.settle()
    assertTrue(phone.servers.first().isGone)
    assertTrue("listener: IOException" in phone.logged)
    phone.servedWatch(WALK)
  }

  /** `stop` does not wait for the sessions, and neither does the next start. */
  @Test
  fun aStartBesideASessionThatIsStillEndingServesTheWatch() {
    phone.listen()
    val (storing, go) = phone.holdNext("the store of the walk") { phone.onEmit = it }
    val old = WatchStores()
    old.walks += ActivityOffer(WALK, null, "1", "<gpx/>")
    val first = phone.watch(old)
    storing.within("the walk")
    phone.addressIs(WORK)
    phone.settle()
    val stores = WatchStores()
    phone.servedWatch(WALK_B, stores)
    assertEquals("the old session has not ended", 0, phone.logged.count { it in CLOSED_LINES })
    go.countDown()
    assertEquals(CloseReason.PEER_CLOSED, first.reason())
    eventually("the old session's end") { "listener: closed LOCAL" in phone.logged }
    assertStillServed(stores)
    assertEquals(2, phone.servers.size)
  }

  // The pairing.

  @Test
  fun anUnpairEndsTheListenerAndItsSession() {
    phone.listen()
    val watch = phone.servedWatch(WALK)
    phone.link.state.unpair()
    assertSaid("on", "off, not paired")
    assertCut(watch)
  }

  @Test
  fun anotherWatchsPairingEndsTheOldOnesSession() {
    phone.listen()
    val old = phone.servedWatch(WALK)
    phone.pair(PairingKeys.other)
    assertSaid("on", "on")
    assertCut(old)
    phone.servedWatch(WALK_B, identity = PairingKeys.other)
    assertEquals("the old one is not let in again", CloseReason.TLS_REFUSED, phone.watch().reason())
  }

  @Test
  fun theSameWatchPairedAgainChangesNothing() {
    phone.listen()
    val stores = WatchStores()
    phone.servedWatch(WALK, stores)
    phone.pair()
    assertSaid("on")
    assertEquals(1, phone.servers.size)
    assertStillServed(stores)
  }

  @Test
  fun anUnpairAndAnotherWatchsPairingBeforeTheWorkerLooksEndTheOldSession() {
    phone.listen()
    val old = phone.servedWatch(WALK)
    val go = phone.holdALook()
    phone.link.state.unpair()
    phone.pair(PairingKeys.other)
    go.countDown()
    assertSaid("on", "on")
    assertCut(old)
    phone.servedWatch(WALK_B, identity = PairingKeys.other)
  }

  /** The stored pin is then the one it was started with, and says nothing of the unpair. */
  @Test
  fun anUnpairAndTheSameWatchsPairingBeforeTheWorkerLooksEndTheOldSessionToo() {
    phone.listen()
    val old = phone.servedWatch(WALK)
    val go = phone.holdALook()
    phone.link.state.unpair()
    phone.pair()
    go.countDown()
    assertSaid("on", "on")
    assertCut(old)
    phone.servedWatch(WALK_B)
  }

  /** The pin is looked at before the key. */
  @Test
  fun aNewPairingEndsTheRunningSessionBeforeTheKeyIsLookedAt() {
    phone.listen()
    val old = phone.servedWatch(WALK)
    phone.link.pins.put(PairingKeys.other.spkiHash())
    val go = phone.holdALook()
    assertTrue(phone.accepted.single().isClosed)
    assertEquals(0, phone.open().size)
    go.countDown()
    assertSaid("on", "on")
    assertCut(old)
    phone.servedWatch(WALK_B, identity = PairingKeys.other)
  }

  /** The watch's end of the pairing's own connection is held open here, and the pairing is announced only after that. */
  @Test
  fun aNewPairingEndsTheRunningSessionAsSoonAsItsPinIsStored() {
    for ((what, sync) in mapOf<String, () -> Unit>("a store" to {}, "a store that throws" to { throw IOException("a path") })) {
      ListeningEnd(tmp.newFolder()).use { phone ->
        phone.listen()
        val old = phone.servedWatch(WALK)
        phone.emitted.clear()
        PairingWatch(PairingKeys.other).use { watch ->
          val (closing, go) = phone.holdNext("the end of the pairing's connection") { watch.beforeEnd = it }
          val outcome = CompletableFuture<PairFailureKind?>()
          phone.onSync = sync
          phone.link.pairing.pair(watch.qr, outcome::complete)
          closing.within("$what: the last of the pairing's messages")
          eventually("$what: the end of the session") { phone.accepted.single().isClosed }
          assertEquals("$what: announced", emptyList<Any>(), phone.emitted.toList())
          phone.settle()
          go.countDown()
          assertEquals(what, if (what == "a store") null else PairFailureKind.FAILED, outcome.get(WAIT_S, TimeUnit.SECONDS))
        }
        phone.onSync = {}
        assertCut(old, phone)
        phone.settle()
        assertEquals("$what: one start for both notes", 2, phone.servers.size)
        phone.servedWatch(WALK_B, identity = PairingKeys.other)
      }
    }
  }

  /** The listener is told of it all the same, and finds the pin it was started with. */
  @Test
  fun aPairingWhoseStoreFailsWithTheOldPinStillThereChangesNothing() {
    assumeFalse("root writes to any folder", System.getProperty("user.name") == "root")
    phone.listen()
    val stores = WatchStores()
    phone.servedWatch(WALK, stores)
    val folder = pinFile.parentFile!!
    val outcome = CompletableFuture<PairFailureKind?>()
    PairingWatch(PairingKeys.other).use { watch ->
      check(folder.setWritable(false))
      try {
        phone.link.pairing.pair(watch.qr, outcome::complete)
        assertEquals(PairFailureKind.FAILED, outcome.get(WAIT_S, TimeUnit.SECONDS))
        assertNotNull("the pairing did not get as far as the store", watch.pin)
      } finally {
        folder.setWritable(true)
      }
    }
    assertSaid("on")
    assertEquals(1, phone.servers.size)
    assertStillServed(stores)
  }

  /** The clock stands still, so it is not the next try that ends it. */
  @Test
  fun aNewPairingWhoseFirstLookThrowsEndsTheSessionWithItsSecondNote() {
    phone.listen()
    val old = phone.servedWatch(WALK)
    phone.link.pins.put(PairingKeys.other.spkiHash())
    phone.onLink = {
      phone.onLink = {}
      throw IllegalStateException("no link")
    }
    listening.pairingMayHaveChanged()
    assertSaid("on", "IllegalStateException")
    assertFalse(phone.accepted.single().isClosed)
    phone.link.state.announce()
    assertSaid("on", "IllegalStateException", "on")
    assertCut(old)
  }

  /** The old watch's session has the pin of its handshake, and would go on for as long as the key cannot be looked at. */
  @Test
  fun anotherWatchsPairingEndsTheOldOnesSessionAlsoWhileTheKeyCannotBeLookedAt() {
    phone.listen()
    val old = phone.servedWatch(WALK)
    phone.onKeyLook = { throw KeyStoreException("busy") }
    phone.pair(PairingKeys.other)
    // The announcement cannot be read either, so the listener is told twice and looks once or twice.
    phone.settle()
    val failed = phone.said()
    assertTrue("$failed", failed == listOf("on", "KeyStoreException") || failed == listOf("on", "KeyStoreException", "KeyStoreException"))
    assertEquals(0, phone.open().size)
    assertCut(old)
    phone.onKeyLook = {}
    phone.advance(TEN_SECONDS)
    phone.settle()
    assertEquals(failed + "on", phone.said())
    phone.servedWatch(WALK_B, identity = PairingKeys.other)
  }

  /**
   * [end] comes while the watch has a route only in part, after [before]. No clock moves by itself here, so no time limit
   * ends the session. The route goes to [next] then, if a watch is paired.
   */
  private fun assertARouteIsCut(
    what: String,
    before: ListeningEnd.() -> Unit = {},
    next: Identity = PairingKeys.other,
    end: ListeningEnd.() -> Unit,
  ) =
    ListeningEnd(tmp.newFolder()).use { phone ->
      phone.queue(ROUTE, "g".repeat(2_000_000))
      phone.listen()
      val stores = WatchStores()
      val old = phone.watch(stores, vanishAt = 300_000)
      old.vanished.within("the middle of the route")
      phone.before()
      phone.settle()
      assertFalse("$what: too early", phone.accepted.single().isClosed)
      phone.end()
      eventually("$what: the end of the session") { phone.accepted.first().isClosed }
      assertTrue("$what: a reset", phone.accepted.first().wasReset)
      old.goOn()
      assertCut(old, phone)
      assertEquals(what, emptyList<String>(), stores.saved.toList())
      assertTrue(what, phone.isQueued(ROUTE))
      if (phone.link.pins.get() == null) return@use
      phone.listening.cameToFront()
      phone.settle()
      val others = WatchStores()
      phone.watch(others, next)
      phone.event("routeSaved", ROUTE)
      assertEquals(what, listOf(ROUTE), others.saved.toList())
      assertFalse(what, phone.isQueued(ROUTE))
    }

  @Test
  fun anUnpairAndANewPairingEndARunningSessionAtOnce() {
    assertARouteIsCut("an unpair") { link.state.unpair() }
    assertARouteIsCut("a new pairing") { pair(PairingKeys.other) }
    // The look after it finds nothing that has changed, or nothing at all.
    assertARouteIsCut("an unpair, and the same watch again", next = PairingKeys.watch) {
      val go = holdALook()
      link.state.unpair()
      pair()
      go.countDown()
    }
    assertARouteIsCut("an unpair, and a look that throws") {
      onLink = { throw IllegalStateException("no link") }
      link.state.unpair()
    }
  }

  @Test
  fun anUnpairAndANewPairingEndAtOnceAlsoASessionThatWasToldToCloseBefore() {
    val leaves: ListeningEnd.() -> Unit = {
      listening.left()
      advance(SECOND)
      eventually("the end of the worker") { workers.none { it.isAlive } }
    }
    for ((why, before) in mapOf<String, ListeningEnd.() -> Unit>("another address" to { addressIs(WORK) }, "the app has left" to leaves)) {
      assertARouteIsCut("$why, an unpair", before) { link.state.unpair() }
      assertARouteIsCut("$why, a new pairing", before) { pair(PairingKeys.other) }
    }
    assertARouteIsCut("its accept loop has ended, and a new pairing in the same look") {
      val go = holdALook()
      open().single().breakDown()
      eventually("the end of the accept thread") { Thread.getAllStackTraces().keys.none { it.name == "link-listener" } }
      pair(PairingKeys.other)
      go.countDown()
      settle()
      assertTrue("before the next try", accepted.single().isClosed)
      advance(TEN_SECONDS)
    }
  }

  /** Any other end closes as before. */
  @Test
  fun anotherAddressClosesARunningSessionAsBefore() {
    phone.listen()
    val old = phone.servedWatch(WALK)
    phone.addressIs(WORK)
    assertSaid("on", "on")
    eventually("the end of the phone's session") { phone.accepted.single().isClosed }
    assertFalse("a reset", phone.accepted.single().wasReset)
    assertEquals(CloseReason.PEER_CLOSED, old.reason())
  }

  @Test
  fun nothingOfAWalkIsStoredWhenAnUnpairOrANewPairingEndsItsSessionHalfway() {
    for ((what, end) in mapOf<String, ListeningEnd.() -> Unit>("an unpair" to { link.state.unpair() }, "a new pairing" to { pair(PairingKeys.other) })) {
      ListeningEnd(tmp.newFolder()).use { phone ->
        phone.listen()
        val stores = WatchStores()
        stores.walks += ActivityOffer(WALK, null, "1", "g".repeat(2_000_000))
        val old = phone.watch(stores, stallAt = 300_000)
        old.vanished.within("the middle of the walk")
        phone.end()
        eventually("$what: the end of the session") { phone.accepted.single().isClosed }
        old.goOn()
        old.reasonWithThePhoneGone()
        assertEquals(what, emptyList<String>(), phone.staged())
        assertEquals(what, listOf(WALK), stores.walks.map { it.activityId })
      }
    }
  }

  /** The look at the key is the announcement's own here, and it goes wrong with the pin already stored. */
  @Test
  fun aPairingWhoseAnnouncementThrowsIsListenedForAtOnce() {
    phone.addressIs(HOME)
    listening.cameToFront()
    assertSaid("off, not paired")
    val here = Thread.currentThread()
    phone.onKeyLook = { if (Thread.currentThread() === here) throw OutOfMemoryError("no memory") }
    assertThrows(OutOfMemoryError::class.java) { phone.pair() }
    assertSaid("off, not paired", "on")
    phone.servedWatch(WALK)
  }

  @Test
  fun anUnpairWhoseClearFailsEndsTheSessionsAndThenItListensAgain() {
    assumeFalse("root writes to any folder", System.getProperty("user.name") == "root")
    phone.listen()
    val watch = phone.servedWatch(WALK)
    check(pinFile.parentFile!!.setWritable(false))
    try {
      assertThrows(IOException::class.java) { phone.link.state.unpair() }
    } finally {
      pinFile.parentFile!!.setWritable(true)
    }
    assertSaid("on", "on")
    assertCut(watch)
    phone.servedWatch(WALK_B)
  }

  /** What was true when the look began: with it a listener would start for a watch that is unpaired, or with the app away. */
  @Test
  fun newsThatComesDuringTheLookIsLookedAtBeforeAnythingIsOpened() {
    fun openedAfter(news: ListeningEnd.() -> Unit): List<Any> = ListeningEnd(tmp.newFolder()).use { phone ->
      phone.pair()
      phone.addressIs(HOME)
      val (there, go) = phone.holdNext("the look") { phone.onKeyLook = it }
      phone.listening.cameToFront()
      there.within("the look")
      phone.news()
      go.countDown()
      phone.settle()
      phone.opens.map { it.first }
    }
    assertEquals(emptyList<Any>(), openedAfter { listening.left() })
    assertEquals(emptyList<Any>(), openedAfter { link.state.unpair() })
    assertEquals(emptyList<Any>(), openedAfter { addressIs(null) })
    assertEquals(listOf<Any>(WORK), openedAfter { addressIs(WORK) })
  }

  /** Too late for the look before: what was started is ended by the next one. */
  @Test
  fun whatEndsItWhileItStartsLeavesNothingOpen() {
    val steps = mapOf<String, ListeningEnd.(() -> Unit) -> Unit>(
      "open" to { hook -> onOpen = { hook() } },
      "start" to { onStart = it },
      "announce" to { onAnnounce = it },
    )
    val ends = mapOf<String, ListeningEnd.() -> Unit>(
      "not paired" to { link.state.unpair() },
      "no Wi-Fi" to { addressIs(null) },
      "left" to {
        listening.left()
        advance(SECOND)
      },
    )
    for ((step, hold) in steps) for ((why, end) in ends) ListeningEnd(tmp.newFolder()).use { phone ->
      val (there, go) = phone.holdNext(step) { hook -> phone.hold(hook) }
      phone.pair()
      phone.addressIs(HOME)
      phone.listening.cameToFront()
      there.within(step)
      phone.end()
      go.countDown()
      phone.settle()
      assertEquals("$why at the $step", listOf("on", "off, $why"), phone.said())
      assertEquals("$why at the $step", 0, phone.open().size)
    }
  }

  // What fails.

  /** [breakIt] makes the first try fail, and what it returns mends it. The second one comes by itself, and not before its time. */
  private fun assertTriedAgain(line: String, breakIt: ListeningEnd.() -> (() -> Unit)) = ListeningEnd(tmp.newFolder()).use { phone ->
    phone.link.pins.put(PairingKeys.watch.spkiHash())
    val mend = phone.breakIt()
    phone.addressIs(HOME)
    phone.listening.cameToFront()
    phone.settle()
    assertEquals(listOf(line), phone.said())
    assertEquals("$line: left open", 0, phone.open().size)
    mend()
    phone.advance(TEN_SECONDS - 1)
    phone.settle()
    assertEquals("$line: before its time", listOf(line), phone.said())
    phone.advance(1)
    phone.settle()
    assertEquals(listOf(line, "on"), phone.said())
    phone.servedWatch(WALK)
    Unit
  }

  @Test
  fun aLookOrAStartThatFailsIsTriedAgainWithNoNewTrigger() {
    assertTriedAgain("IllegalStateException") {
      onLink = { throw IllegalStateException("no link") }
      ({ onLink = {} })
    }
    assertTriedAgain("KeyStoreException") {
      onKeyLook = { throw KeyStoreException("busy") }
      ({ onKeyLook = {} })
    }
    assertTriedAgain("SecurityException") {
      onWatch = { throw SecurityException("not allowed on wlan0") }
      ({ onWatch = { it.tell() } })
    }
    assertTriedAgain("IOException") {
      onOpen = { throw IOException("no socket on 192.0.2.7") }
      ({ onOpen = {} })
    }
    assertTriedAgain("OutOfMemoryError") {
      onStart = { throw OutOfMemoryError("unable to create native thread") }
      ({ onStart = {} })
    }
  }

  /** There is no listener then whose stop would close the server socket. */
  @Test
  fun aListenerThatCannotBeMadeLeavesNoServerSocketOpen() = assertTriedAgain("OutOfMemoryError") {
    onOpen = {
      onNewThread = {
        onNewThread = {}
        throw OutOfMemoryError("no memory for a thread")
      }
    }
    ({ onOpen = {} })
  }

  /** What has to end it does not hang on a look that works. */
  @Test
  fun whatEndsTheListenerEndsItAtOnceAlsoWhenTheLookThenThrows() {
    val ends = mapOf<String, ListeningEnd.(breakTheLook: () -> Unit) -> Unit>(
      "an unpair" to { breakTheLook ->
        breakTheLook()
        link.state.unpair()
      },
      "another address" to { breakTheLook ->
        breakTheLook()
        addressIs(WORK)
      },
      "a time away that was too long" to { breakTheLook ->
        // The look that is held has got past what breaks, so it is the next one that throws.
        val go = holdALook()
        breakTheLook()
        listening.left()
        advance(SECOND)
        listening.cameToFront()
        go.countDown()
      },
    )
    for ((what, end) in ends) ListeningEnd(tmp.newFolder()).use { phone ->
      phone.listen()
      val watch = phone.servedWatch(WALK)
      phone.end { phone.onLink = { throw IllegalStateException("no link") } }
      phone.settle()
      assertEquals(what, 0, phone.open().size)
      if (what == "an unpair") assertCut(watch, phone) else assertEquals(what, CloseReason.PEER_CLOSED, watch.reason())
      assertEquals(what, "IllegalStateException", phone.said().last())
      // The unpair has removed it. This leaves no note, so that only the second try can find it.
      phone.link.pins.put(PairingKeys.watch.spkiHash())
      phone.onLink = {}
      phone.advance(TEN_SECONDS)
      phone.settle()
      assertEquals(what, "on", phone.said().last())
      assertEquals(what, 2, phone.servers.size)
    }
  }

  // A listener that stops accepting with nobody having stopped it.

  @Test
  fun aListenerWhoseServerSocketIsClosedByAnotherIsReplacedAfterTenSeconds() {
    phone.listen()
    val watch = phone.servedWatch(WALK)
    phone.open().single().breakDown()
    eventually("the news of it") { "listening: IOException" in phone.logged }
    assertSaid("on", "IOException")
    assertEquals(0, phone.open().size)
    assertEquals(0, phone.announcements.count { it.isOut })
    assertEquals(CloseReason.PEER_CLOSED, watch.reason())
    phone.advance(TEN_SECONDS - 1)
    assertSaid("on", "IOException")
    phone.advance(1)
    assertSaid("on", "IOException", "on")
    phone.servedWatch(WALK_B)
  }

  /** Nothing has to wait then: what is listened on next is another socket for another reason. */
  @Test
  fun aListenerThatBrokeDownAndHadToEndAnywayIsReplacedAtOnce() {
    phone.listen()
    val go = phone.holdALook()
    phone.open().single().breakDown()
    eventually("the end of the accept thread") { Thread.getAllStackTraces().keys.none { it.name == "link-listener" } }
    phone.addressIs(WORK)
    go.countDown()
    assertSaid("on", "on")
    phone.servedWatch(WALK)
  }

  /** A stop does not wait for the accept thread, so that one can end with the next listener already there. */
  @Test
  fun theEndOfAnOldAcceptThreadIsNoNewsOfTheNextListener() {
    phone.listen()
    val (ending, go) = phone.holdNext("the last accept") { phone.onLastAccept = it }
    phone.addressIs(WORK)
    ending.within("the last accept")
    phone.settle()
    assertEquals(2, phone.servers.size)
    go.countDown()
    eventually("the end of the old accept thread") { Thread.getAllStackTraces().keys.count { it.name == "link-listener" } == 1 }
    assertSaid("on", "on")
    phone.servedWatch(WALK)
    assertEquals(1, phone.open().size)
  }

  @Test
  fun aListenerThatBreaksDownWithTheAppAwayIsNotReplaced() {
    phone.listen()
    listening.left()
    phone.open().single().breakDown()
    eventually("the end of the listener") { phone.open().isEmpty() }
    phone.advance(SECOND)
    eventually("the end of the worker") { phone.workers.none { it.isAlive } }
    assertSaid("on", "off, left")
    assertEquals(0, phone.open().size)
  }

  @Test
  fun aPinThatCannotBeReadIsTriedAgainAndIsNotReadAsUnpaired() {
    pinFile.mkdirs()
    phone.addressIs(HOME)
    listening.cameToFront()
    phone.settle()
    val line = phone.said().single()
    assertTrue(line, line.endsWith("Exception"))
    pinFile.delete()
    phone.link.pins.put(PairingKeys.watch.spkiHash())
    phone.advance(TEN_SECONDS)
    assertSaid(line, "on")
  }

  /** It says nothing against the watch that is being served. */
  @Test
  fun aLookThatThrowsLeavesTheListenerThatRunsAloneAndIsRepeated() {
    phone.listen()
    val stores = WatchStores()
    phone.servedWatch(WALK, stores)
    phone.onKeyLook = { throw KeyStoreException("busy") }
    listening.pairingMayHaveChanged()
    assertSaid("on", "KeyStoreException")
    assertStillServed(stores)
    phone.onKeyLook = {}
    // With no note, so that only the second look can find it.
    pinFile.delete()
    phone.advance(TEN_SECONDS)
    assertSaid("on", "KeyStoreException", "off, not paired")
  }

  /** A pin that was not read is not another one. */
  @Test
  fun aPinThatCannotBeReadLeavesTheListenerThatRunsAlone() {
    phone.listen()
    val stores = WatchStores()
    phone.servedWatch(WALK, stores)
    pinFile.delete()
    pinFile.mkdirs()
    listening.pairingMayHaveChanged()
    phone.settle()
    assertEquals(2, phone.said().size)
    assertStillServed(stores)
    pinFile.delete()
  }

  @Test
  fun nothingIsTriedAgainOnceTheAppHasLeft() {
    phone.onOpen = { throw IOException("no socket") }
    phone.pair()
    phone.addressIs(HOME)
    listening.cameToFront()
    assertSaid("IOException")
    listening.left()
    phone.advance(TEN_SECONDS)
    assertSaid("IOException", "off, left")
    assertEquals(1, phone.opens.size)
  }

  @Test
  fun aCallFromOutsideDoesNotWaitForTheRetry() {
    phone.onOpen = {
      phone.onOpen = {}
      throw IOException("no socket")
    }
    phone.pair()
    phone.addressIs(HOME)
    listening.cameToFront()
    assertSaid("IOException")
    phone.addressIs(WORK)
    assertSaid("IOException", "on")
  }

  @Test
  fun anAnnouncementThatCannotBeTakenBackHoldsNothingUp() {
    phone.listen()
    phone.onWithdraw = {
      phone.onWithdraw = {}
      throw IllegalArgumentException("not registered")
    }
    phone.addressIs(WORK)
    assertSaid("on", "IllegalArgumentException", "on")
  }

  @Test
  fun aWorkerThatCannotStartThrowsAtNobodyAndTheNextCallTriesAgain() {
    phone.onWorker = {
      phone.onWorker = {}
      throw OutOfMemoryError("unable to create native thread")
    }
    phone.pair()
    phone.addressIs(HOME)
    listening.cameToFront()
    assertSaid("OutOfMemoryError")
    listening.pairingMayHaveChanged()
    assertSaid("OutOfMemoryError", "on")
  }

  @Test
  fun aLogThatThrowsBreaksNothing() {
    phone.onLog = { throw IllegalStateException("no log") }
    phone.onOpen = {
      phone.onOpen = {}
      throw IOException("no socket")
    }
    phone.pair()
    phone.addressIs(HOME)
    listening.cameToFront()
    phone.settle()
    phone.advance(TEN_SECONDS)
    phone.settle()
    phone.servedWatch(WALK)
    phone.addressIs(null)
    assertSaid("IOException", "on", "off, no Wi-Fi")
  }

  @Test
  fun anInterruptOfTheWorkerIsOnlyOneMoreLook() {
    phone.listen()
    phone.workers.single().interrupt()
    phone.addressIs(WORK)
    assertSaid("on", "on")
    assertEquals(1, phone.workers.size)
  }

  /** The main thread makes these calls. A call that waited for the worker would wait for this test, which holds it. */
  @Test
  fun callsFromOutsideReturnWhileTheWorkerIsStuck() {
    phone.listen()
    val stores = WatchStores()
    phone.servedWatch(WALK, stores)
    val go = phone.holdALook()
    listening.left()
    listening.cameToFront()
    phone.addressIs(HOME)
    listening.pairingMayHaveChanged()
    assertStillServed(stores)
    listening.unpairAsked()
    assertEquals("the worker is still held", 1L, go.count)
    go.countDown()
    assertSaid("on", "on")
  }

  /** Their limits count in it: with another clock a test that moves this one would show nothing of them. */
  @Test
  fun theSessionsGoByTheClockOfTheListening() {
    phone.listen()
    phone.servedWatch(WALK)
    assertTrue("${phone.askedTheClock}", "link-session" in phone.askedTheClock)
  }

  @Test
  fun aWakeWithNothingOpenDoesNothing() {
    phone.queue(ROUTE)
    listening.wake()
    phone.listen()
    listening.wake()
    val stores = WatchStores()
    phone.watch(stores)
    phone.event("routeSaved", ROUTE)
    assertEquals(listOf(ROUTE), stores.saved.toList())
  }
}

package codes.madera.crossfog.platform

import codes.madera.crossfog.link.ActivityOffer
import codes.madera.crossfog.link.CloseReason
import codes.madera.crossfog.link.PhoneService
import codes.madera.crossfog.link.spkiHash
import java.io.File
import java.io.IOException
import java.net.BindException
import java.security.KeyStoreException
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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

  // The three conditions.

  @Test
  fun itListensOnceAllThreeHoldInWhateverOrderTheyCome() {
    val conditions = mapOf<String, ListeningEnd.() -> Unit>(
      "in front" to { listening.cameToFront() },
      "paired" to { pair() },
      "on Wi-Fi" to { listening.addressIs(HOME) },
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

  @Test
  fun aPinWhoseKeyIsGoneIsNoPairingAndStays() {
    phone.hasKey = false
    phone.link.pins.put(PairingKeys.watch.spkiHash())
    listening.addressIs(HOME)
    listening.cameToFront()
    assertSaid("off, not paired")
    assertTrue("only the status clears it", pinFile.exists())
    phone.hasKey = true
    listening.pairingMayHaveChanged()
    assertSaid("off, not paired", "on")
  }

  /** Each line is said once, however often it is looked at. */
  @Test
  fun theLogSaysWhyNothingListensAndGivesTheFirstReasonThatFits() {
    listening.cameToFront()
    assertSaid("off, not paired")
    phone.link.state.announce()
    listening.addressIs(HOME)
    listening.addressIs(null)
    assertSaid("off, not paired")
    phone.pair()
    assertSaid("off, not paired", "off, no Wi-Fi")
    listening.addressIs(HOME)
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
    listening.addressIs(HOME)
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
    listening.addressIs(WORK)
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
    listening.addressIs(WORK)
    assertSaid("on", "on")
    assertEquals(listOf(HOME, WORK), phone.opens.map { it.first })
    assertEquals(CloseReason.PEER_CLOSED, watch.reason())
    phone.servedWatch(WALK_B)
    assertEquals(listOf(HOME, WORK), phone.announcements.map { it.address })
  }

  @Test
  fun theSameAddressAgainIsNoNews() {
    phone.listen()
    listening.addressIs(HOME)
    assertSaid("on")
    assertEquals(1, phone.servers.size)
  }

  @Test
  fun anAddressThatIsGoneEndsTheListener() {
    phone.listen()
    listening.addressIs(null)
    assertSaid("on", "off, no Wi-Fi")
    assertEquals(0, phone.open().size)
  }

  @Test
  fun anAddressThatWasGoneBeforeTheWorkerLooksEndsTheListenerAsWell() {
    phone.listen()
    val go = phone.holdALook()
    listening.addressIs(null)
    listening.addressIs(HOME)
    go.countDown()
    assertSaid("on", "on")
    assertEquals(2, phone.servers.size)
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
    listening.addressIs(HOME)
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
    listening.addressIs(null)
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
    listening.addressIs(WORK)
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
    listening.addressIs(WORK)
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
    listening.addressIs(WORK)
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
    listening.addressIs(WORK)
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
    assertEquals(CloseReason.PEER_CLOSED, watch.reason())
  }

  @Test
  fun anotherWatchsPairingEndsTheOldOnesSession() {
    phone.listen()
    val old = phone.servedWatch(WALK)
    phone.pair(PairingKeys.other)
    assertSaid("on", "on")
    assertEquals(CloseReason.PEER_CLOSED, old.reason())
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
    assertEquals(CloseReason.PEER_CLOSED, old.reason())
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
    assertEquals(CloseReason.PEER_CLOSED, old.reason())
    phone.servedWatch(WALK_B)
  }

  /** The old watch's session has the pin of its handshake, and would go on for as long as the key cannot be looked at. */
  @Test
  fun anotherWatchsPairingEndsTheOldOnesSessionAlsoWhileTheKeyCannotBeLookedAt() {
    phone.listen()
    val old = phone.servedWatch(WALK)
    phone.onKeyLook = { throw KeyStoreException("busy") }
    phone.pair(PairingKeys.other)
    assertSaid("on", "KeyStoreException")
    assertEquals(0, phone.open().size)
    assertEquals(CloseReason.PEER_CLOSED, old.reason())
    phone.onKeyLook = {}
    phone.advance(TEN_SECONDS)
    assertSaid("on", "KeyStoreException", "on")
    phone.servedWatch(WALK_B, identity = PairingKeys.other)
  }

  /** The look at the key is the announcement's own here, and it goes wrong with the pin already stored. */
  @Test
  fun aPairingWhoseAnnouncementThrowsIsListenedForAtOnce() {
    listening.addressIs(HOME)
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
    assertEquals(CloseReason.PEER_CLOSED, watch.reason())
    phone.servedWatch(WALK_B)
  }

  /** What was true when the look began: with it a listener would start for a watch that is unpaired, or with the app away. */
  @Test
  fun newsThatComesDuringTheLookIsLookedAtBeforeAnythingIsOpened() {
    fun openedAfter(news: ListeningEnd.() -> Unit): List<Any> = ListeningEnd(tmp.newFolder()).use { phone ->
      phone.pair()
      phone.listening.addressIs(HOME)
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
    assertEquals(emptyList<Any>(), openedAfter { listening.addressIs(null) })
    assertEquals(listOf<Any>(WORK), openedAfter { listening.addressIs(WORK) })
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
      "no Wi-Fi" to { listening.addressIs(null) },
      "left" to {
        listening.left()
        advance(SECOND)
      },
    )
    for ((step, hold) in steps) for ((why, end) in ends) ListeningEnd(tmp.newFolder()).use { phone ->
      val (there, go) = phone.holdNext(step) { hook -> phone.hold(hook) }
      phone.pair()
      phone.listening.addressIs(HOME)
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
    phone.listening.addressIs(HOME)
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
        listening.addressIs(WORK)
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
      assertEquals(what, CloseReason.PEER_CLOSED, watch.reason())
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
    listening.addressIs(WORK)
    go.countDown()
    assertSaid("on", "on")
    phone.servedWatch(WALK)
  }

  /** A stop does not wait for the accept thread, so that one can end with the next listener already there. */
  @Test
  fun theEndOfAnOldAcceptThreadIsNoNewsOfTheNextListener() {
    phone.listen()
    val (ending, go) = phone.holdNext("the last accept") { phone.onLastAccept = it }
    listening.addressIs(WORK)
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
    eventually("the end of the worker") { phone.workers.none { it.isAlive } }
    assertSaid("on", "off, left")
    assertEquals(0, phone.open().size)
  }

  @Test
  fun aPinThatCannotBeReadIsTriedAgainAndIsNotReadAsUnpaired() {
    pinFile.mkdirs()
    listening.addressIs(HOME)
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
    phone.hasKey = false
    phone.advance(TEN_SECONDS)
    assertSaid("on", "KeyStoreException", "off, not paired")
    phone.hasKey = true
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
    listening.addressIs(HOME)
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
    listening.addressIs(HOME)
    listening.cameToFront()
    assertSaid("IOException")
    listening.addressIs(WORK)
    assertSaid("IOException", "on")
  }

  @Test
  fun anAnnouncementThatCannotBeTakenBackHoldsNothingUp() {
    phone.listen()
    phone.onWithdraw = {
      phone.onWithdraw = {}
      throw IllegalArgumentException("not registered")
    }
    listening.addressIs(WORK)
    assertSaid("on", "IllegalArgumentException", "on")
  }

  @Test
  fun aWorkerThatCannotStartThrowsAtNobodyAndTheNextCallTriesAgain() {
    phone.onWorker = {
      phone.onWorker = {}
      throw OutOfMemoryError("unable to create native thread")
    }
    phone.pair()
    listening.cameToFront()
    assertSaid("OutOfMemoryError")
    listening.addressIs(HOME)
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
    listening.addressIs(HOME)
    listening.cameToFront()
    phone.settle()
    phone.advance(TEN_SECONDS)
    phone.settle()
    phone.servedWatch(WALK)
    listening.addressIs(null)
    assertSaid("IOException", "on", "off, no Wi-Fi")
  }

  @Test
  fun anInterruptOfTheWorkerIsOnlyOneMoreLook() {
    phone.listen()
    phone.workers.single().interrupt()
    listening.addressIs(WORK)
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
    listening.addressIs(HOME)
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

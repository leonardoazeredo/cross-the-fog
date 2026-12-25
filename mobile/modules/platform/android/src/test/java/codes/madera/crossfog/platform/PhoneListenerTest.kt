package codes.madera.crossfog.platform

import codes.madera.crossfog.link.ActivityOffer
import codes.madera.crossfog.link.Clock
import codes.madera.crossfog.link.CloseReason
import codes.madera.crossfog.link.WifiLimits
import java.io.IOException
import java.security.KeyStoreException
import java.util.concurrent.CountDownLatch
import kotlin.concurrent.thread
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

private const val ROUTE_A = "0b6b7a6e-4a53-4d6e-9a53-1f3f1d3a0001"
private const val ROUTE_B = "0b6b7a6e-4a53-4d6e-9a53-1f3f1d3a0002"
private const val WALK = "0b6b7a6e-4a53-4d6e-9a53-1f3f1d3a0003"
private const val WALK_B = "0b6b7a6e-4a53-4d6e-9a53-1f3f1d3a0004"

/** The phone's listener against real watch ends over loopback. [after] checks every way out for what it may leave. */
class PhoneListenerTest {
  @get:Rule val tmp: TemporaryFolder = TemporaryFolder()

  private val opened = mutableListOf<AutoCloseable>()
  private val held = mutableListOf<CountDownLatch>()
  private val stores = WatchStores()
  private lateinit var phone: ListenerEnd

  @Before
  fun before() {
    phone = ListenerEnd(tmp.newFolder())
  }

  @After
  fun after() {
    // A test that failed must not leave a hook waiting.
    held.forEach { it.countDown() }
    // The listener first: its end may not depend on the other side's.
    try {
      if (!phone.hasEnded) phone.listener.stop()
    } finally {
      opened.forEach { it.close() }
      phone.close()
    }
  }

  private fun watch(stores: WatchStores = this.stores, vanishAt: Long = Long.MAX_VALUE) =
    WatchEnd(phone.connect(), stores, vanishAt = vanishAt).also(opened::add)

  /** A watch whose session is ready on the phone, which can come after the watch's own ready. */
  private fun readyWatch(): WatchEnd {
    val before = phone.readySessions
    return watch().also { eventually("the phone's ready") { phone.readySessions > before } }
  }

  /** A host that connects and says nothing. */
  private fun silentHost() = phone.connect().also(opened::add)

  /** The same, once the phone has made its session: each is made on its own thread, so two at once could come in either order. */
  private fun silentHostWithSession() {
    val before = phone.sessions.size
    silentHost()
    phone.session(before)
  }

  /** A latch a hook waits at. */
  private fun gate() = CountDownLatch(1).also(held::add)

  private fun walk(id: String) = ActivityOffer(id, null, "1", "<gpx/>")

  /** Holds the next session at the moment it is about to be ready; returns what says that it is there and what lets it go. */
  private fun holdNextReady() = held.holdNext("the turn of the held session") { phone.beforeReady = it }

  /** Holds the next [count] loads of the key. */
  private fun holdNextLoads(count: Int): Pair<CountDownLatch, CountDownLatch> {
    val there = CountDownLatch(count)
    val go = gate()
    phone.onLoad = {
      if (there.count > 0) {
        there.countDown()
        go.within("the key")
      }
    }
    return there to go
  }

  /** A route and a wake that must reach [stores]. */
  private fun assertServed(route: String = ROUTE_B) {
    phone.queue(route)
    phone.listener.wake()
    phone.event("routeSaved", route)
    assertEquals(1, stores.saved.count { it == route })
  }

  // One session after the other.

  @Test
  fun aRouteAndAWalkGoThroughAndSoTheyDoInTheNextSession() {
    phone.start()
    phone.queue(ROUTE_A)
    stores.walks += walk(WALK)
    val first = watch()
    phone.event("routeSaved", ROUTE_A)
    phone.event("activityStaged", WALK)
    eventually("the watch's walk confirmed") { stores.walks.isEmpty() }
    first.hangUp()
    assertEquals(CloseReason.LOCAL, first.reason())
    assertEquals(CloseReason.PEER_CLOSED, phone.session(0).reason())
    phone.queue(ROUTE_B)
    stores.walks += walk(WALK_B)
    watch()
    phone.event("routeSaved", ROUTE_B)
    phone.event("activityStaged", WALK_B)
    assertEquals(listOf(ROUTE_A, ROUTE_B), stores.saved.toList())
  }

  /** The driver would take a read that times out for the end of the stream. */
  @Test
  fun theSocketOfASessionHasNoReadTimeout() {
    phone.start()
    readyWatch()
    assertEquals(0, phone.accepted.single().soTimeout)
  }

  @Test
  fun aRefusedRouteIsSetAsideAndTheNextGoesOutInTheSameSession() {
    phone.start()
    stores.refused += ROUTE_A
    phone.queue(ROUTE_A)
    val watch = readyWatch()
    phone.event("routeSetAside", ROUTE_A)
    assertFalse(phone.isQueued(ROUTE_A))
    assertServed(ROUTE_B)
    assertEquals(1, phone.sessions.size)
    assertEquals("the session is open", 1L, phone.session(0).closed.count)
    watch.hangUp()
  }

  /** The endpoint must hear it, or it would go on as if the route were out of the queue. */
  @Test
  fun aRefusalThatCannotBeAppliedClosesTheSession() {
    phone.start()
    stores.refused += ROUTE_A
    phone.queue(ROUTE_A)
    phone.onRefused = { throw IllegalStateException("cannot set aside") }
    watch()
    assertEquals(CloseReason.STORE_FAILED, phone.session(0).reason())
    assertTrue(phone.isQueued(ROUTE_A))
    assertTrue("the ledger heard of the close", phone.ledgerTexts.any { ROUTE_A in it })
  }

  // The newest watch wins.

  /** A watch that stopped reading and answering in the middle of a route, with its socket left open. */
  private fun vanishedInARoute(): WatchEnd {
    phone.queue(ROUTE_A, "g".repeat(2_000_000))
    return watch(vanishAt = 300_000).also { it.vanished.within("the middle of the route") }
  }

  @Test
  fun aWatchThatVanishedInTheMiddleOfARouteComesBackAndIsServedAtOnce() {
    phone.start()
    vanishedInARoute()
    assertEquals(emptyList<String>(), stores.saved.toList())
    watch()
    phone.event("routeSaved", ROUTE_A)
    assertEquals(CloseReason.LOCAL, phone.session(0).reason())
    assertEquals("the new session is open", 1L, phone.session(1).closed.count)
    assertEquals("saved once", listOf(ROUTE_A), stores.saved.toList())
    assertEquals("announced once", 1, phone.emitted.size)
    assertEquals("a count was written", emptyList<String>(), phone.ledgerTexts.filter { ROUTE_A in it })
  }

  @Test
  fun ofTwoConnectionsTheFirstAcceptedTurnsReadyLastAndTheSecondGoesOn() {
    phone.start()
    val (there, go) = holdNextReady()
    val stale = WatchStores()
    val first = watch(stale)
    there.within("the first one's ready")
    readyWatch()
    phone.queue(ROUTE_A)
    go.countDown()
    assertEquals(CloseReason.LOCAL, phone.session(0).reason())
    assertEquals("nothing was offered on it", null, phone.session(0).info!!.inFlight)
    first.reason()
    assertEquals(emptyList<String>(), stale.saved.toList())
    assertServed()
    assertEquals(setOf(ROUTE_A, ROUTE_B), stores.saved.toSet())
    assertEquals("the second session is open", 1L, phone.session(1).closed.count)
  }

  /** Cut for a stranger's place while its last bytes were being read. */
  @Test
  fun aConnectionThatTurnsReadyAfterItWasToldToCloseReplacesNothing() {
    phone.start()
    readyWatch()
    val (there, go) = holdNextReady()
    val late = watch(WatchStores())
    there.within("the late one's ready")
    repeat(PhoneListener.MAX_STRANGERS) { silentHost() }
    eventually("the late one's socket closed") { phone.accepted[1].isClosed }
    phone.queue(ROUTE_A)
    val told = CountDownLatch(1)
    val goOn = gate()
    phone.onReady = {
      told.countDown()
      goOn.within("the wake")
    }
    go.countDown()
    told.within("its ready passed on")
    phone.listener.wake()
    phone.event("routeSaved", ROUTE_A)
    // Something it could offer. Not before the ready session has looked at the queue again, or that one could take it.
    eventually("the ready session's look at an empty queue") { phone.foundNoRoute }
    phone.queue(ROUTE_B)
    goOn.countDown()
    phone.session(1).reason()
    assertEquals("nothing was offered on it", null, phone.session(1).info!!.inFlight)
    late.reason()
    assertServed()
    assertEquals("the ready session is open", 1L, phone.session(0).closed.count)
  }

  @Test
  fun aWakeAfterTheWatchCameBackGoesToTheNewSession() {
    phone.start()
    val old = vanishedInARoute()
    watch()
    phone.event("routeSaved", ROUTE_A)
    assertFalse("the old driver has not ended", phone.accepted[0].isClosed)
    assertServed(ROUTE_B)
    old.close()
    eventually("the old driver's end") { phone.accepted[0].isClosed }
    assertServed(WALK)
  }

  @Test
  fun aWakeWithoutASessionDoesNothingAndTheNextSessionFindsTheRoute() {
    phone.start()
    phone.queue(ROUTE_A)
    phone.listener.wake()
    watch().apply {
      phone.event("routeSaved", ROUTE_A)
      hangUp()
      reason()
    }
    eventually("the first session's end") { phone.accepted[0].isClosed }
    phone.queue(ROUTE_B)
    phone.listener.wake()
    assertTrue(phone.isQueued(ROUTE_B))
    watch()
    phone.event("routeSaved", ROUTE_B)
  }

  // Strangers.

  @Test
  fun aHostWithAnotherKeyAndASilentOneLeaveTheReadySessionAlone() {
    phone.start()
    readyWatch()
    silentHost()
    val stranger = WatchEnd(phone.connect(), WatchStores(), PairingKeys.other).also(opened::add)
    assertEquals(CloseReason.TLS_REFUSED, stranger.reason())
    assertServed()
    assertEquals(1L, phone.session(0).closed.count)
  }

  /** The clock stands still, so no limit of a driver ends one: only the listener can. */
  private fun withAClockThatStandsStill() {
    phone.start().close()
    val still = object : Clock {
      override fun nowMillis() = 0L
    }
    phone = ListenerEnd(tmp.newFolder(), WifiLimits.PHONE, still).start()
  }

  @Test
  fun fiftySilentHostsLeaveThreeDriversAndTheWatchGetsThrough() {
    withAClockThatStandsStill()
    phone.onStart = {
      val open = phone.accepted.count { !it.isClosed }
      if (open > PhoneListener.MAX_STRANGERS) throw AssertionError("$open connections")
    }
    repeat(50) { silentHost() }
    phone.awaitStarts(50)
    assertEquals("a driver too many at a start", emptyList<String>(), phone.logged.filter { "AssertionError" in it })
    eventually("three drivers") { threads("link-session") == PhoneListener.MAX_STRANGERS }
    assertEquals("the newest stay", List(3) { false }, phone.accepted.takeLast(3).map { it.isClosed })
    readyWatch()
    assertServed()
  }

  private fun threads(name: String) = Thread.getAllStackTraces().keys.count { it.name == name }

  @Test
  fun theReadySessionTakesNoStrangersPlaceAndIsNotTheOneToGo() {
    withAClockThatStandsStill()
    readyWatch()
    repeat(3) { silentHostWithSession() }
    assertEquals(List(4) { false }, phone.accepted.map { it.isClosed })
    silentHost()
    phone.awaitStarts(5)
    assertEquals("only the oldest stranger went", listOf(false, true, false, false, false), phone.accepted.map { it.isClosed })
    assertEquals("this end's own doing, not a failure of the link", CloseReason.LOCAL, phone.session(1).reason())
    assertServed()
  }

  /** Its session is over, but its driver waits for the end of the stream, with its threads and its socket. */
  @Test
  fun aHostThatWasRefusedAndStaysKeepsItsPlaceUntilItsDriverHasEnded() {
    withAClockThatStandsStill()
    repeat(3) { silentHost().getOutputStream().write(ByteArray(64) { 'x'.code.toByte() }) }
    repeat(3) { assertEquals(CloseReason.TLS_FAILED, phone.session(it).reason()) }
    assertEquals(List(3) { false }, phone.accepted.map { it.isClosed })
    silentHost()
    phone.awaitStarts(4)
    assertEquals("the oldest went", listOf(true, false, false, false), phone.accepted.map { it.isClosed })
  }

  // The key.

  @Test
  fun aSlowLoadOfTheKeyHoldsUpNoOtherConnection() {
    phone.start()
    val (there, go) = holdNextLoads(1)
    silentHost()
    there.within("the first load")
    readyWatch()
    assertServed()
    go.countDown()
  }

  /** A driver that hangs in the Keystore does not end when its socket is closed, so closing alone would be no limit. */
  @Test
  fun aKeystoreThatHangsIsNotAskedByMoreThanTheStrangersPlaces() {
    phone.start()
    val (there, go) = holdNextLoads(3)
    repeat(3) { silentHost() }
    there.within("three loads")
    watch()
    phone.awaitAcceptThreadIn(Thread.State.WAITING)
    assertEquals(3, phone.starts.size)
    assertEquals("only the oldest is told to go", listOf(true, false, false, false), phone.accepted.map { it.isClosed })
    go.countDown()
    assertServed()
  }

  @Test
  fun aStrangerThatTurnsReadyFreesItsPlaceAtOnce() {
    phone.start()
    val (loading, load) = holdNextLoads(1)
    silentHost()
    loading.within("the load that hangs")
    val (there, go) = holdNextReady()
    watch(WatchStores())
    there.within("the watch's first connection")
    silentHostWithSession()
    watch()
    phone.awaitAcceptThreadIn(Thread.State.WAITING)
    go.countDown()
    // The oldest still hangs, and made no session.
    phone.session(2).ready.within("the watch's second connection")
    assertServed()
    load.countDown()
  }

  @Test
  fun aKeyThatDoesNotLoadIsAskedForAgainByTheNextConnection() {
    phone.start()
    phone.onLoad = {
      phone.onLoad = {}
      throw KeyStoreException("no key for 127.0.0.1")
    }
    silentHost()
    eventually("the end of the first connection") { phone.accepted.firstOrNull()?.isClosed == true }
    readyWatch()
    assertServed()
    assertEquals(listOf("link session: KeyStoreException"), phone.logged.toList())
  }

  /** More often than there are places, so that a place that is not freed shows. */
  @Test
  fun aConnectionThatCannotStartFreesItsPlace() {
    phone.start()
    fun fourFail(what: String, set: (() -> Unit) -> Unit) {
      val before = phone.accepted.size
      set { throw OutOfMemoryError("for 127.0.0.1") }
      repeat(4) { silentHost() }
      eventually("$what: every socket closed") { phone.accepted.size == before + 4 && phone.accepted.all { it.isClosed } }
      set {}
    }
    fourFail("streams") { phone.onStreams = it }
    fourFail("start") { phone.onStart = it }
    fourFail("key") { phone.onLoad = it }
    repeat(3) { silentHost() }
    phone.awaitStarts(4 + 4 + 3)
    assertEquals("all three have a place", List(3) { false }, phone.accepted.takeLast(3).map { it.isClosed })
    assertEquals(List(8) { "listener: OutOfMemoryError" } + List(4) { "link session: OutOfMemoryError" }, phone.logged.toList())
    readyWatch()
    assertServed()
  }

  // The accept loop.

  @Test
  fun anAcceptThatFailsIsLoggedAndTheLoopGoesOn() {
    var failures = 3
    phone.onAccept = { if (failures-- > 0) throw if (failures == 1) OutOfMemoryError() else IOException("too many files at 127.0.0.1") }
    // Not even the log may end it.
    phone.onLog = { throw IllegalStateException("no log") }
    phone.start()
    readyWatch()
    assertServed()
    assertEquals(listOf("listener: IOException", "listener: OutOfMemoryError", "listener: IOException"), phone.logged.toList())
  }

  @Test
  fun aStopCutsThePauseAfterAFailedAcceptShort() {
    phone.start().close()
    phone = ListenerEnd(tmp.newFolder(), acceptPauseMs = 60_000)
    phone.onAccept = { throw IOException("too many files") }
    phone.start()
    phone.awaitAcceptThreadIn(Thread.State.TIMED_WAITING)
    phone.listener.stop()
    phone.awaitEnd()
    assertEquals("it does not spin", 1, phone.acceptCalls)
  }

  @Test
  fun aServerSocketClosedByAnotherEndsTheListenerOnceItsSessionHasEnded() {
    phone.start()
    val watch = readyWatch()
    phone.server.close()
    eventually("the end of the accept thread") { threads("link-listener") == 0 }
    // More than one line if the close was still under way at the first look.
    assertEquals(setOf("listener: SocketException"), phone.logged.toSet())
    assertServed()
    assertFalse(phone.hasEnded)
    watch.hangUp()
    phone.awaitEnd()
  }

  // Stop. That each leaves one end signal and no thread is what `after` checks.

  @Test
  fun aStopWithoutAnyConnectionEndsIt() {
    phone.start()
    eventually("the first accept") { phone.acceptCalls == 1 }
    phone.listener.stop()
    phone.awaitEnd()
    assertEquals("its own close is no news", emptyList<String>(), phone.logged.toList())
  }

  @Test
  fun aSecondStartThrowsAndTheListenerRunsOn() {
    phone.start()
    assertThrows(IllegalThreadStateException::class.java) { phone.listener.start() }
    readyWatch()
    assertServed()
  }

  @Test
  fun aStopInTheHandshakeDoesNotWaitForASilentHost() {
    withAClockThatStandsStill()
    repeat(2) { silentHost() }
    phone.awaitStarts(2)
    phone.listener.stop()
    phone.awaitEnd()
  }

  @Test
  fun aStopInASessionClosesItInOrder() {
    phone.start()
    val watch = readyWatch()
    phone.listener.stop()
    assertEquals("the watch hears a close, not a cut", CloseReason.PEER_CLOSED, watch.reason())
    assertEquals(CloseReason.LOCAL, phone.session(0).reason())
    phone.awaitEnd()
  }

  /** The driver hears of a stop only after the chunk, and the chunk may hold a whole walk. */
  @Test
  fun aWalkInTheChunkTheSessionWorksThroughAtAStopIsNotStoredAndTheWatchKeepsIt() {
    phone.start()
    val (there, go) = held.holdNext("the store") { phone.beforeStore = it }
    stores.walks += walk(WALK)
    val watch = watch()
    there.within("the walk at the phone")
    phone.listener.stop()
    go.countDown()
    watch.reason()
    phone.awaitEnd()
    assertEquals("the walk still waits on the watch", listOf(WALK), stores.walks.map { it.activityId })
    assertEquals(emptyList<String>(), phone.staged())
    assertEquals(emptyList<Any>(), phone.emitted.toList())
  }

  /** The first session is told to close by a second watch's, and a walk may be in its hands then too. */
  @Test
  fun aWalkInTheHandsOfASessionThatIsReplacedIsNotStoredAndTheWatchKeepsIt() {
    phone.start()
    val (there, go) = held.holdNext("the store") { phone.beforeStore = it }
    stores.walks += walk(WALK)
    watch()
    there.within("the walk at the phone")
    watch(WatchStores())
    eventually("two ready sessions") { phone.readySessions == 2 }
    go.countDown()
    assertEquals(CloseReason.STORE_FAILED, phone.session(0).reason())
    assertEquals("the walk still waits on the watch", listOf(WALK), stores.walks.map { it.activityId })
    assertEquals(emptyList<String>(), phone.staged())
    assertEquals(emptyList<Any>(), phone.emitted.toList())
  }

  /** Stops the listener where [at] holds a session whose hello and walk have arrived with the end of the handshake. */
  private fun stopBeforeReady(at: (() -> Unit) -> Unit) {
    phone.start()
    phone.queue(ROUTE_A)
    phone.losesWrites = true
    val stores = CountDownLatch(1)
    phone.beforeStore = stores::countDown
    val (there, go) = held.holdNext("the stop", at)
    HastyWatch(phone.connect(), listOf(walk(WALK))).also(opened::add).send()
    there.within("the session's step")
    phone.listener.stop()
    go.countDown()
    phone.awaitEnd()
    assertEquals("the session never came to the walk", 0L, stores.count)
    assertEquals(CloseReason.STORE_FAILED, phone.session(0).reason())
    assertEquals("nothing was offered on it", null, phone.session(0).info!!.inFlight)
    assertTrue(phone.isQueued(ROUTE_A))
    assertEquals(emptyList<String>(), phone.staged())
    assertEquals(emptyList<Any>(), phone.emitted.toList())
  }

  /** An unpair then comes too late for the handshake. */
  @Test
  fun aStopRightAfterTheHandshakesLookAtThePinStoresNoWalkAndOffersNoRoute() = stopBeforeReady { phone.afterPin = it }

  @Test
  fun aStopRightBeforeReadyStoresNoWalkAndOffersNoRoute() = stopBeforeReady { phone.beforeReady = it }

  /** That the hasty watch's walk does arrive: without a stop it is stored. */
  @Test
  fun theSameWatchWithoutAStopHasItsWalkStored() {
    phone.start()
    HastyWatch(phone.connect(), listOf(walk(WALK))).also(opened::add).send()
    phone.event("activityStaged", WALK)
    assertEquals(listOf(WALK), phone.staged())
  }

  @Test
  fun aStopWhileTheQueueIsReadOffersNoRoute() {
    phone.start()
    phone.queue(ROUTE_A)
    val (there, go) = held.holdNext("the read of the queue") { phone.onNextQueued = it }
    watch()
    there.within("the read of the queue")
    phone.listener.stop()
    go.countDown()
    phone.awaitEnd()
    assertEquals("nothing was offered", null, phone.session(0).info!!.inFlight)
    assertTrue(phone.isQueued(ROUTE_A))
    assertEquals(emptyList<String>(), stores.saved.toList())
  }

  /** The walk is on the phone by then, so the watch must hear it. */
  @Test
  fun aStoreThatIsUnderWayAtAStopFinishesAndIsConfirmed() {
    phone.start()
    val (there, go) = held.holdNext("the event of the store") { phone.onEmit = it }
    stores.walks += walk(WALK)
    val watch = watch()
    there.within("the stored walk's event")
    phone.listener.stop()
    go.countDown()
    watch.reason()
    assertEquals(emptyList<ActivityOffer>(), stores.walks.toList())
    assertEquals(listOf(WALK), phone.staged())
  }

  // The log.

  @Test
  fun eachConnectionThatClosesLeavesOneLineWithTheReason() {
    phone.start()
    readyWatch().hangUp()
    assertEquals(CloseReason.PEER_CLOSED, phone.session(0).reason())
    val stranger = WatchEnd(phone.connect(), WatchStores(), PairingKeys.other).also(opened::add)
    stranger.reason()
    assertEquals(CloseReason.TLS_FAILED, phone.session(1).reason())
    // Not even a log that throws may keep the ledger from hearing of the close.
    phone.onLog = { throw IllegalStateException("no log") }
    vanishedInARoute()
    phone.listener.stop()
    assertEquals(CloseReason.LOCAL, phone.session(2).reason())
    val lines = listOf("listener: closed PEER_CLOSED", "listener: closed TLS_FAILED", "listener: closed LOCAL")
    assertEquals(lines, phone.logged.toList())
  }

  @Test
  fun stopsFromSeveralThreadsAndFromInsideAnEventGiveOneEnd() {
    phone.start()
    // An end callback that throws is the callback's own trouble.
    phone.onEnd = { throw IllegalStateException("not my day") }
    phone.onReady = { phone.listener.stop() }
    val watch = watch()
    watch.reason()
    List(4) { thread { phone.listener.stop() } }.forEach { it.join() }
    phone.awaitEnd()
    phone.listener.stop()
    phone.listener.wake()
  }

  @Test
  fun aStopReturnsWhileTheKeystoreHangsAndTheEndWaitsForIt() {
    phone.start()
    val (there, go) = holdNextLoads(3)
    repeat(3) { silentHost() }
    there.within("three loads")
    silentHost()
    phone.awaitAcceptThreadIn(Thread.State.WAITING)
    phone.listener.stop()
    eventually("the end of the accept thread") { threads("link-listener") == 0 }
    assertTrue("the one that waited for a place too", phone.accepted.all { it.isClosed })
    assertFalse(phone.hasEnded)
    go.countDown()
    phone.awaitEnd()
  }

  @Test
  fun aConnectionTakenAsTheListenerStopsIsClosedAndNotServed() {
    phone.start()
    phone.onStreams = {
      phone.onStreams = {}
      phone.listener.stop()
    }
    silentHost()
    phone.awaitEnd()
    assertEquals(0, phone.starts.size)
    assertEquals(1, phone.accepted.size)
  }

  @Test
  fun aStopBetweenThePlaceAndTheStartStillEndsTheDriver() {
    withAClockThatStandsStill()
    phone.onStart = { phone.listener.stop() }
    silentHost()
    phone.awaitEnd()
    assertEquals(1, phone.starts.size)
  }
}

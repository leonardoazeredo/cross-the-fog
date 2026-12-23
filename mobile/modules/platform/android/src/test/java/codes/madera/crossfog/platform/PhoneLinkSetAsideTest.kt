package codes.madera.crossfog.platform

import codes.madera.crossfog.link.ActivityOffer
import codes.madera.crossfog.link.ActivityOutbox
import codes.madera.crossfog.link.ByteStream
import codes.madera.crossfog.link.Clock
import codes.madera.crossfog.link.CloseInfo
import codes.madera.crossfog.link.CloseReason
import codes.madera.crossfog.link.ItemKind
import codes.madera.crossfog.link.ItemRef
import codes.madera.crossfog.link.ItemRefusedException
import codes.madera.crossfog.link.LinkEvents
import codes.madera.crossfog.link.PhoneEndpoint
import codes.madera.crossfog.link.Refusal
import codes.madera.crossfog.link.RefusalReason
import codes.madera.crossfog.link.Revision
import codes.madera.crossfog.link.RouteOffer
import codes.madera.crossfog.link.SaveResult
import codes.madera.crossfog.link.WatchEndpoint
import codes.madera.crossfog.link.WatchRouteStore
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import javax.crypto.spec.SecretKeySpec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** The phone's link over its real stores, against a real watch endpoint that refuses some routes. */
class PhoneLinkSetAsideTest {
  @get:Rule val tmp = TemporaryFolder()

  private val key = SecretKeySpec(ByteArray(32) { 7 }, "AES")
  private val a = "0b6b7a6e-4a53-4d6e-9a53-1f3f1d3a0001"
  private val b = "0b6b7a6e-4a53-4d6e-9a53-1f3f1d3a0002"
  private val emitted = mutableListOf<Pair<String, Map<String, Any?>>>()
  private var syncFails = false
  private var linkSyncFails = false
  /** Run as a route is being stored, before it replaces the old copy. */
  private var whileStoring: () -> Unit = {}
  private val outboxDir get() = File(tmp.root, "outbox")
  private val aside get() = File(outboxDir, "aside")

  private var stores = StagingStores()
  private lateinit var link: PhoneLink

  @Before
  fun start() {
    link = newLink()
  }

  private fun outbox() = stores.forDir(outboxDir, StoreKind.OUTBOX, { key }) { if (syncFails) throw IOException("sync") }

  private fun newLink() = PhoneLink(
    staging = stores.forDir(File(tmp.root, "staging"), StoreKind.STAGING, { key }, {}),
    outbox = StagingStore(
      outboxDir,
      key,
      StoreKind.OUTBOX,
      syncDir = { if (syncFails) throw IOException("sync") },
      beforeRename = { whileStoring() },
    ),
    linkDir = File(tmp.root, "link"),
    syncDir = { if (linkSyncFails) throw IOException("sync") },
    identityPresent = { true },
  ) { name, payload -> emitted += name to payload }

  private fun restart() {
    stores = StagingStores()
    link = newLink()
  }

  private fun routeJson(id: String, gpx: String) =
    """{"routeId":"$id","name":"Route","createdAt":"2026-11-16T10:00:00Z","gpx":"$gpx"}""".toByteArray()

  private fun queue(id: String, age: Long, gpx: String = "<gpx>$id</gpx>") {
    link.routes.queue(id, routeJson(id, gpx))
    File(outboxDir, "$id.bin").setLastModified(age * 1_000_000)
  }

  /** A plain file where the aside folder belongs makes every move fail. */
  private fun blockTheMove() {
    aside.deleteRecursively()
    outboxDir.mkdirs()
    aside.writeText("x")
  }

  /** A folder that cannot be read still opens and renames the files in it, so only the listing fails. */
  private fun <T> whileTheListingFails(block: () -> T): T {
    check(outboxDir.setReadable(false))
    try {
      assertNull("the listing must fail", outboxDir.listFiles())
      return block()
    } finally {
      outboxDir.setReadable(true)
    }
  }

  /** A folder where the count file's temporary name belongs makes every write fail before its rename. */
  private val countWrites get() = File(tmp.root, "link/set-aside.v1.tmp")

  private fun blockCountWrites() = check(countWrites.mkdirs())

  private fun unblockCountWrites() = check(countWrites.delete())

  private fun queuedGpx() = Frames.parseRouteOffer(outbox().read(a)!!).gpx

  private class Pipe : ByteStream {
    private val pending = ByteArrayOutputStream()

    override fun write(bytes: ByteArray) = pending.write(bytes)

    override fun close() = Unit

    fun drain(): ByteArray = pending.toByteArray().also { pending.reset() }
  }

  private class Session(val offered: List<String>, val closes: List<CloseReason>)

  /** One session, run until neither end has anything more to say. */
  private fun session(refuse: Set<String> = setOf(a)): Session {
    val offered = mutableListOf<String>()
    val closes = mutableListOf<CloseReason>()
    val toWatch = Pipe()
    val toPhone = Pipe()
    val clock = object : Clock {
      override fun nowMillis() = 0L
    }
    val events = link.events
    val phone = PhoneEndpoint(toWatch, clock, link.routes, link.sink, object : LinkEvents by events {
      override fun closedWith(info: CloseInfo) {
        closes += info.reason
        events.closedWith(info)
      }
    })
    val watch = WatchEndpoint(
      toPhone,
      clock,
      object : WatchRouteStore {
        override fun save(offer: RouteOffer): SaveResult {
          offered += offer.routeId
          if (offer.routeId in refuse) throw ItemRefusedException(RefusalReason.UNREADABLE)
          return SaveResult.SAVED
        }
      },
      object : ActivityOutbox {
        override fun next(): ActivityOffer? = null

        override fun delete(activityId: String) = Unit
      },
      object : LinkEvents {
        override fun ready() = Unit

        override fun closed(reason: CloseReason, itemId: String?) = Unit
      },
    )
    phone.open()
    watch.open()
    while (true) {
      val up = toWatch.drain()
      val down = toPhone.drain()
      if (up.isEmpty() && down.isEmpty()) return Session(offered, closes)
      watch.onBytes(up, 0, up.size)
      phone.onBytes(down, 0, down.size)
    }
  }

  private fun setAsides() = emitted.filter { it.first == "routeSetAside" }

  private fun notice(id: String, gpx: String = "<gpx>$id</gpx>") =
    "routeSetAside" to mapOf<String, Any?>("routeId" to id, "revision" to Revision.of(gpx))

  private fun assertFails(session: Session) {
    assertEquals(listOf(a), session.offered)
    assertEquals(listOf(CloseReason.STORE_FAILED), session.closes)
  }

  @Test
  fun aSetAsideThatKeepsFailingIsGivenUpOnTheThirdAndTheRouteBehindGoesOut() {
    queue(a, 1)
    queue(b, 2)
    blockTheMove()
    repeat(2) { assertFails(session()) }
    assertEquals(emptyList<Any>(), emitted)
    val third = session()
    assertEquals(listOf(a, b), third.offered)
    assertEquals(emptyList<CloseReason>(), third.closes)
    assertEquals(listOf(notice(a)), setAsides())
    assertEquals(emptyList<String>(), session().offered)
    assertEquals(listOf(notice(a)), setAsides())
    assertTrue("kept", File(outboxDir, "$a.bin").isFile)
  }

  @Test
  fun aGivenUpRouteStaysSoAfterARestart() {
    queue(a, 1)
    blockTheMove()
    repeat(3) { session() }
    restart()
    queue(b, 2)
    assertEquals(listOf(b), session().offered)
    assertEquals(listOf(notice(a)), setAsides())
    assertTrue(File(outboxDir, "$a.bin").isFile)
  }

  @Test
  fun theCountOfFailedSetAsidesSurvivesARestart() {
    queue(a, 1)
    queue(b, 2)
    blockTheMove()
    repeat(2) { assertFails(session()) }
    restart()
    assertEquals(listOf(a, b), session().offered)
    assertEquals(listOf(notice(a)), setAsides())
  }

  @Test
  fun aSetAsideThatLaterWorksClearsTheCount() {
    queue(a, 1)
    blockTheMove()
    repeat(2) { assertFails(session()) }
    aside.delete()
    assertEquals(emptyList<CloseReason>(), session().closes)
    assertEquals(listOf(notice(a)), setAsides())
    // Staged through the store: queue() would clear the count this test checks.
    outbox().stage(a, routeJson(a, "<gpx>$a</gpx>"))
    blockTheMove()
    repeat(2) { assertFails(session()) }
    assertEquals(listOf(notice(a)), setAsides())
  }

  @Test
  fun aGivenUpRouteQueuedAgainIsOfferedWithAFreshCount() {
    for (gpx in listOf("<gpx>edited</gpx>", "<gpx>$a</gpx>")) {
      queue(a, 1)
      blockTheMove()
      repeat(3) { session() }
      emitted.clear()
      queue(a, 1, gpx)
      repeat(2) { assertFails(session()) }
      assertEquals(gpx, emptyList<Any>(), emitted)
      assertEquals(listOf(a), session().offered)
      assertEquals(gpx, listOf(notice(a, gpx)), setAsides())
    }
  }

  @Test
  fun aGivenUpRouteQueuedAgainIsOfferedEvenWhenTheQueueingSyncFails() {
    queue(a, 1)
    blockTheMove()
    repeat(3) { session() }
    syncFails = true
    assertThrows(IOException::class.java) { link.routes.queue(a, routeJson(a, "<gpx>edited</gpx>")) }
    assertEquals("<gpx>edited</gpx>", link.routes.nextQueued()?.gpx)
    syncFails = false
    restart()
    assertEquals("<gpx>edited</gpx>", link.routes.nextQueued()?.gpx)
  }

  private fun giveUp() {
    queue(a, 1)
    blockTheMove()
    repeat(3) { session() }
  }

  private fun assertQueueFails() =
    assertThrows(IOException::class.java) { link.routes.queue(a, routeJson(a, "<gpx>edited</gpx>")) }

  private fun assertStillGivenUp() {
    assertEquals(emptyList<String>(), session(refuse = emptySet()).offered)
    assertEquals(listOf(notice(a)), setAsides())
  }

  @Test
  fun aQueueThatStoresNothingLeavesTheRouteGivenUp() {
    giveUp()
    whileStoring = { throw IOException("full") }
    repeat(2) { assertQueueFails() }
    assertEquals("<gpx>$a</gpx>", queuedGpx())
    assertStillGivenUp()
    restart()
    assertStillGivenUp()
  }

  @Test
  fun aCountThatCannotBePutBackIsHeldAndWrittenAtTheNextOffer() {
    giveUp()
    whileStoring = {
      blockCountWrites()
      throw IOException("full")
    }
    assertQueueFails()
    assertStillGivenUp()
    unblockCountWrites()
    assertStillGivenUp()
    restart()
    assertStillGivenUp()
  }

  @Test
  fun aClearThatFailsAfterItsRenameIsUndoneInTheFileAtTheNextOffer() {
    giveUp()
    linkSyncFails = true
    assertQueueFails()
    linkSyncFails = false
    assertStillGivenUp()
    restart()
    assertStillGivenUp()
  }

  @Test
  fun theCountOfARouteNoLongerQueuedIsDroppedAtTheNextOffer() {
    queue(a, 1)
    queue(b, 2)
    blockTheMove()
    repeat(2) { assertFails(session()) }
    assertEquals(listOf(a, b), session(refuse = emptySet()).offered)
    queue(b, 2)
    session(refuse = emptySet())
    assertEquals("set-aside1\n", File(tmp.root, "link/set-aside.v1").readText())
  }

  @Test
  fun aMoveThatWorkedBeforeTheSyncFailedIsAnnouncedAndTheSessionGoesOn() {
    queue(a, 1)
    queue(b, 2)
    syncFails = true
    val s = session()
    assertEquals(listOf(a, b), s.offered)
    assertEquals(emptyList<CloseReason>(), s.closes)
    assertEquals(listOf(notice(a)), setAsides())
    assertTrue(File(aside, "$a.bin").isFile)
  }

  @Test
  fun aFailedSetAsideIsStillCountedWhenTheListingFailsToo() {
    queue(a, 1)
    blockTheMove()
    val refusal = Refusal(ItemRef(ItemKind.ROUTE, a), RefusalReason.UNREADABLE, Revision.of("<gpx>$a</gpx>"))
    whileTheListingFails {
      repeat(2) { assertThrows(IOException::class.java) { link.events.itemRefused(refusal) } }
      assertEquals(emptyList<Any>(), emitted)
      link.events.itemRefused(refusal)
    }
    assertEquals(listOf(notice(a)), setAsides())
    assertEquals(emptyList<String>(), session().offered)
    assertEquals(listOf(notice(a)), setAsides())
  }

  @Test
  fun aListingThatFailsForgetsNoGivenUpRoute() {
    queue(a, 1)
    blockTheMove()
    repeat(3) { session() }
    whileTheListingFails { assertNull(link.routes.nextQueued()) }
    assertEquals(emptyList<String>(), session().offered)
    restart()
    assertEquals(emptyList<String>(), session().offered)
    assertEquals(listOf(notice(a)), setAsides())
  }

  @Test
  fun aQueueThatCannotClearTheCountThrowsAndStagesNothingUntilItCan() {
    queue(a, 1)
    blockTheMove()
    repeat(3) { session() }
    blockCountWrites()
    repeat(2) { assertThrows(IOException::class.java) { link.routes.queue(a, routeJson(a, "<gpx>edited</gpx>")) } }
    assertEquals("<gpx>$a</gpx>", queuedGpx())
    assertEquals("still given up", emptyList<String>(), session().offered)
    unblockCountWrites()
    queue(a, 1, "<gpx>edited</gpx>")
    restart()
    assertEquals(listOf(a), session(refuse = emptySet()).offered)
  }

  @Test
  fun aRouteWithNoCountIsQueuedWhileTheCountFileCannotBeWritten() {
    queue(a, 1)
    blockTheMove()
    repeat(3) { session() }
    blockCountWrites()
    queue(b, 2)
    assertEquals(listOf(b), session().offered)
  }

  @Test
  fun aCountWhoseClearWasNotWrittenDoesNotComeBackAfterARouteIsQueued() {
    queue(a, 1)
    blockTheMove()
    repeat(2) { assertFails(session()) }
    blockCountWrites()
    aside.delete()
    session()
    assertEquals(listOf(notice(a)), setAsides())
    assertThrows(IOException::class.java) { link.routes.queue(a, routeJson(a, "<gpx>$a</gpx>")) }
    unblockCountWrites()
    queue(a, 1)
    restart()
    blockTheMove()
    repeat(2) { assertFails(session()) }
  }

  @Test
  fun aCountFileThatCannotBeReadIsReplacedWhenARouteIsQueued() {
    queue(a, 1)
    blockTheMove()
    repeat(3) { session() }
    val counts = File(tmp.root, "link/set-aside.v1")
    check(counts.setReadable(false))
    restart()
    queue(a, 1)
    counts.setReadable(true)
    restart()
    assertEquals(listOf(a), session(refuse = emptySet()).offered)
  }

  @Test
  fun aReadThatKeepsFailingIsGivenUpWithTheRefusedRevision() {
    // a directory where the file belongs: listed as queued, and every read of it fails
    File(outboxDir, "$a.bin").mkdirs()
    val refusal = Refusal(ItemRef(ItemKind.ROUTE, a), RefusalReason.UNREADABLE, Revision.of("<gpx/>"))
    repeat(2) { assertThrows(IOException::class.java) { link.events.itemRefused(refusal) } }
    link.events.itemRefused(refusal)
    assertEquals(listOf(notice(a, "<gpx/>")), setAsides())
  }
}

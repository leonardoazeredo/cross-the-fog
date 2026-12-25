package codes.madera.crossfog.platform

import android.system.ErrnoException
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

/** The phone's link over its real stores, against a real watch endpoint. */
class PhoneLinkOutboxTest {
  @get:Rule val tmp = TemporaryFolder()

  private val key = SecretKeySpec(ByteArray(32) { 7 }, "AES")
  private val a = "0b6b7a6e-4a53-4d6e-9a53-1f3f1d3a0001"
  private val b = "0b6b7a6e-4a53-4d6e-9a53-1f3f1d3a0002"
  private val emitted = mutableListOf<Pair<String, Map<String, Any?>>>()
  private val logged = mutableListOf<String>()
  private var syncFails = false
  private var outboxKey = key
  /** Routes whose queued file cannot be deleted; an id with `.tmp` is that route's temporary file. */
  private val undeletable = mutableSetOf<String>()
  private var linkSyncFails = false
  /** Run as a route is being stored, before it replaces the old copy. */
  private var whileStoring: () -> Unit = {}
  private val outboxDir get() = File(tmp.root, "outbox")
  private val aside get() = File(outboxDir, "aside")

  private var stores = StagingStores()
  private lateinit var outbox: StagingStore
  private lateinit var link: PhoneLink

  @Before
  fun start() {
    link = newLink()
  }

  private fun newOutbox() = StagingStore(
    outboxDir,
    outboxKey,
    StoreKind.OUTBOX,
    syncDir = { if (syncFails) throw ErrnoException("fsync", 5) },
    delete = { it.name.removeSuffix(".bin") !in undeletable && it.delete() },
    beforeRename = { whileStoring() },
  )

  private fun newLink() = PhoneLink(
    staging = stores.forDir(File(tmp.root, "staging"), StoreKind.STAGING, { key }, {}),
    outbox = newOutbox().also { outbox = it },
    linkDir = File(tmp.root, "link"),
    syncDir = { if (linkSyncFails) throw ErrnoException("fsync", 5) },
    identity = noIdentity(),
    log = { logged += it },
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

  private fun queuedGpx() = Frames.parseRouteOffer(outbox.read(a)!!).gpx

  private class Pipe : ByteStream {
    private val pending = ByteArrayOutputStream()

    override fun write(bytes: ByteArray) = pending.write(bytes)

    override fun close() = Unit

    fun drain(): ByteArray = pending.toByteArray().also { pending.reset() }
  }

  private class Session(val offered: List<String>, val closes: List<CloseReason>)

  /** One session, run until neither end has anything more to say. */
  private fun session(refuse: Set<String> = setOf(a), walks: MutableList<String> = mutableListOf()): Session {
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
        override fun next(): ActivityOffer? = walks.firstOrNull()?.let { ActivityOffer(it, null, "1", "<gpx/>") }

        override fun delete(activityId: String) {
          walks.remove(activityId)
        }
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
    outbox.stage(a, routeJson(a, "<gpx>$a</gpx>"))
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
    assertThrows(ErrnoException::class.java) { link.routes.queue(a, routeJson(a, "<gpx>edited</gpx>")) }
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

  private fun assertQueueFails(failure: Class<out Exception>) =
    assertThrows(failure) { link.routes.queue(a, routeJson(a, "<gpx>edited</gpx>")) }

  private fun assertStillGivenUp() {
    assertEquals(emptyList<String>(), session(refuse = emptySet()).offered)
    assertEquals(listOf(notice(a)), setAsides())
  }

  @Test
  fun aQueueThatStoresNothingLeavesTheRouteGivenUp() {
    giveUp()
    whileStoring = { throw IOException("full") }
    repeat(2) { assertQueueFails(IOException::class.java) }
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
    assertQueueFails(IOException::class.java)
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
    assertQueueFails(ErrnoException::class.java)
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
  fun aListingThatFailsDuringASessionLeavesItOpenForTheWatchsWalks() {
    queue(a, 1)
    val walks = mutableListOf(b)
    val s = whileTheListingFails { session(refuse = emptySet(), walks = walks) }
    assertEquals(emptyList<String>(), s.offered)
    assertEquals(emptyList<CloseReason>(), s.closes)
    assertEquals("the watch was told it is stored", emptyList<String>(), walks)
    assertTrue(File(tmp.root, "staging/$b.bin").isFile)
    assertLogged("queued routes not listed: IOException")
  }

  @Test
  fun aRouteWhoseFileCannotBeReadDoesNotHoldUpTheOneBehindIt() {
    queue(a, 1)
    queue(b, 2)
    check(file(a).setReadable(false))
    try {
      val s = deliver()
      assertEquals(listOf(b), s.offered)
      assertEquals(emptyList<CloseReason>(), s.closes)
      assertEquals("no notice", listOf(saved(b)), emitted)
      assertLogged("queued route not read: FileNotFoundException")
    } finally {
      file(a).setReadable(true)
    }
    assertEquals(listOf(a), deliver().offered)
    assertEquals(listOf(saved(b), saved(a)), emitted)
  }

  @Test
  fun aKeyErrorClosesTheSessionAndMovesNoCount() {
    queue(a, 1)
    queue(b, 2)
    blockTheMove()
    repeat(2) { assertFails(session()) }
    val counts = File(tmp.root, "link/set-aside.v1").readText()
    val ledger = ledgerText()
    outboxKey = SecretKeySpec(ByteArray(5), "AES")
    restart()
    repeat(3) {
      val s = session()
      assertEquals(emptyList<String>(), s.offered)
      assertEquals(listOf(CloseReason.STORE_FAILED), s.closes)
    }
    assertEquals(counts, File(tmp.root, "link/set-aside.v1").readText())
    assertEquals(ledger, ledgerText())
    assertEquals(emptyList<Any>(), emitted)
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

  // ---- a confirmed route that cannot be deleted

  private fun saved(id: String, gpx: String = "<gpx>$id</gpx>") =
    "routeSaved" to mapOf<String, Any?>("routeId" to id, "revision" to Revision.of(gpx))

  private fun deliver() = session(refuse = emptySet())

  private fun file(id: String) = File(outboxDir, "$id.bin")

  private fun ledgerText() = File(tmp.root, "link/ledger.v1").readText()

  private fun closeAs(reason: CloseReason, id: String) = repeat(3) {
    val item = ItemRef(ItemKind.ROUTE, id)
    link.events.closedWith(CloseInfo(reason, item.takeIf { reason == CloseReason.STORE_FAILED }, item))
  }

  private fun assertLogged(line: String) {
    assertTrue("logged $logged", logged.isNotEmpty())
    assertEquals(setOf(line), logged.toSet())
  }

  @Test
  fun aConfirmedRouteThatCannotBeDeletedIsDeliveredAndTheNextGoesOutInTheSameSession() {
    queue(a, 1)
    queue(b, 2)
    closeAs(CloseReason.TIMEOUT, a)
    closeAs(CloseReason.TIMEOUT, b)
    undeletable += a
    val s = deliver()
    assertEquals(listOf(a, b), s.offered)
    assertEquals(emptyList<CloseReason>(), s.closes)
    assertEquals(listOf(saved(a), saved(b)), emitted)
    assertTrue("told confirmed: $a", a !in ledgerText())
    assertLogged("confirmed route not deleted: IOException")
  }

  @Test
  fun aRouteWhoseDeleteKeepsFailingIsNotOfferedAgainAndIsGoneOnceTheDeleteWorks() {
    queue(a, 1)
    undeletable += a
    deliver()
    repeat(3) { assertEquals(emptyList<String>(), deliver().offered) }
    assertEquals(listOf(saved(a)), emitted)
    assertTrue(file(a).isFile)
    undeletable.clear()
    assertEquals(emptyList<String>(), deliver().offered)
    assertTrue(!file(a).exists())
    assertEquals(listOf(saved(a)), emitted)
  }

  @Test
  fun aConfirmedRouteWhoseTemporaryFileCannotBeDeletedIsDeliveredAndNotOfferedAgain() {
    queue(a, 1)
    val stale = File(outboxDir, "$a.tmp").apply { writeText("x") }
    undeletable += stale.name
    assertEquals(listOf(a), deliver().offered)
    assertTrue("the queued copy goes last", file(a).isFile)
    assertEquals(emptyList<String>(), deliver().offered)
    assertEquals(listOf(saved(a)), emitted)
    undeletable.clear()
    assertEquals(emptyList<String>(), deliver().offered)
    assertTrue(!file(a).exists() && !stale.exists())
  }

  @Test
  fun aRouteQueuedAgainWhileItsDeleteIsPendingIsOfferedAndNeverDeletedFirst() {
    for (gpx in listOf("<gpx>edited</gpx>", "<gpx>$a</gpx>")) {
      for (deleteWorksAgain in listOf(false, true)) {
        val case = "$gpx, delete works again: $deleteWorksAgain"
        undeletable += a
        queue(a, 1)
        deliver()
        emitted.clear()
        queue(a, 1, gpx)
        if (deleteWorksAgain) undeletable.clear()
        val s = deliver()
        assertEquals(case, listOf(a), s.offered)
        assertEquals(case, listOf(saved(a, gpx)), emitted)
        undeletable.clear()
        deliver()
        assertTrue(case, !file(a).exists())
      }
    }
  }

  @Test
  fun aPendingDeleteRacingARequeueNeverLosesTheNewCopy() {
    val pool = java.util.concurrent.Executors.newFixedThreadPool(2)
    try {
      repeat(200) { n ->
        queue(a, 1, "<gpx>rev1-$n</gpx>")
        undeletable += a
        link.routes.markDelivered(a, link.routes.nextQueued()!!.revision)
        undeletable.clear()
        val go = java.util.concurrent.CountDownLatch(1)
        val edit = pool.submit { go.await(); queue(a, 2, "<gpx>rev2-$n</gpx>") }
        val offer = pool.submit { go.await(); link.routes.nextQueued() }
        go.countDown()
        edit.get()
        offer.get()
        assertEquals("<gpx>rev2-$n</gpx>", link.routes.nextQueued()?.gpx)
      }
    } finally {
      pool.shutdownNow()
    }
  }

  @Test
  fun aQueueThatCannotClearTheCountLeavesThePendingDeleteAsItWas() {
    queue(a, 1)
    blockTheMove()
    repeat(2) { session() }
    undeletable += a
    deliver()
    blockCountWrites()
    assertThrows(IOException::class.java) { link.routes.queue(a, routeJson(a, "<gpx>edited</gpx>")) }
    assertEquals("the confirmed copy is not offered again", emptyList<String>(), deliver().offered)
    unblockCountWrites()
    queue(a, 1, "<gpx>edited</gpx>")
    undeletable.clear()
    emitted.clear()
    assertEquals(listOf(a), deliver().offered)
    assertEquals(listOf(saved(a, "<gpx>edited</gpx>")), emitted)
  }

  @Test
  fun aQueueThatCannotClearTheCountKeepsTheLedgerCounts() {
    queue(a, 1)
    blockTheMove()
    closeAs(CloseReason.STORE_FAILED, a)
    blockCountWrites()
    assertThrows(IOException::class.java) { link.routes.queue(a, routeJson(a, "<gpx>edited</gpx>")) }
    assertTrue(a in ledgerText())
    assertEquals(emptyList<String>(), deliver().offered)
  }

  @Test
  fun theThirdFailedSetAsideOfARefusedRouteIsLoggedByClassOnly() {
    queue(a, 1)
    blockTheMove()
    repeat(2) { session() }
    logged.clear()
    session()
    assertEquals(listOf("route set-aside failed: IOException"), logged)
  }

  @Test
  fun aQueueThatStoresNothingKeepsThePendingDelete() {
    queue(a, 1)
    undeletable += a
    deliver()
    whileStoring = { throw IOException("full") }
    repeat(2) { assertQueueFails(IOException::class.java) }
    assertEquals("the confirmed copy is not offered again", emptyList<String>(), deliver().offered)
    undeletable.clear()
    assertEquals(emptyList<String>(), deliver().offered)
    assertTrue(!file(a).exists())
    assertEquals(listOf(saved(a)), emitted)
  }

  @Test
  fun aQueueThatFailsAfterTheNewCopyLandedEndsThePendingDelete() {
    queue(a, 1)
    undeletable += a
    deliver()
    undeletable.clear()
    emitted.clear()
    syncFails = true
    assertQueueFails(ErrnoException::class.java)
    syncFails = false
    assertEquals(listOf(a), deliver().offered)
    assertEquals(listOf(saved(a, "<gpx>edited</gpx>")), emitted)
  }

  @Test
  fun aNewInstanceOffersAnUndeletedRouteAgainAndNeverSetsItAside() {
    queue(a, 1)
    undeletable += a
    deliver()
    repeat(3) {
      restart()
      val s = deliver()
      assertEquals(listOf(a), s.offered)
      assertEquals(emptyList<CloseReason>(), s.closes)
    }
    assertEquals(List(4) { saved(a) }, emitted)
  }

  // ---- a set-aside that fails as a session closes

  @Test
  fun aRouteTheLedgerSetsAsideIsAnnouncedOnceAndTheNextGoesOut() {
    queue(a, 1)
    queue(b, 2)
    closeAs(CloseReason.STORE_FAILED, a)
    assertEquals(listOf(b), deliver().offered)
    assertEquals(listOf(notice(a), saved(b)), emitted)
  }

  @Test
  fun aRouteTheLedgerCannotMoveIsGivenUpAndToldOnceAlsoAfterARestart() {
    queue(a, 1)
    queue(b, 2)
    blockTheMove()
    closeAs(CloseReason.STORE_FAILED, a)
    assertTrue(file(a).isFile)
    assertEquals(listOf(notice(a)), emitted)
    restart()
    assertEquals(listOf(b), deliver().offered)
    restart()
    assertEquals(emptyList<String>(), deliver().offered)
    assertEquals(listOf(notice(a), saved(b)), emitted)
    assertTrue(file(a).isFile)
    assertLogged("route set-aside failed: IOException")
  }

  @Test
  fun aRouteTheLedgerCannotMoveIsGivenUpWhenTheListingFailsToo() {
    queue(a, 1)
    blockTheMove()
    whileTheListingFails { closeAs(CloseReason.STORE_FAILED, a) }
    assertEquals(listOf(notice(a)), emitted)
    assertEquals(emptyList<String>(), deliver().offered)
    assertEquals(listOf(notice(a)), emitted)
  }

  @Test
  fun aRouteThatMovedBeforeTheSyncFailedIsAnnouncedOnceAndItsCountsAreForgotten() {
    queue(a, 1)
    queue(b, 2)
    syncFails = true
    closeAs(CloseReason.STORE_FAILED, a)
    assertEquals(listOf(notice(a)), emitted)
    assertTrue(File(aside, "$a.bin").isFile)
    assertTrue(a !in ledgerText())
    syncFails = false
    assertEquals(listOf(b), deliver().offered)
    assertEquals(listOf(notice(a), saved(b)), emitted)
    assertLogged("route set-aside failed: ErrnoException")
  }

  @Test
  fun aNewRevisionQueuedRightAfterAFailedSetAsideIsOffered() {
    for (moveFails in listOf(true, false)) {
      queue(a, 1)
      if (moveFails) blockTheMove() else syncFails = true
      closeAs(CloseReason.STORE_FAILED, a)
      syncFails = false
      emitted.clear()
      queue(a, 1, "<gpx>edited-$moveFails</gpx>")
      assertEquals(listOf(a), deliver().offered)
      assertEquals(listOf(saved(a, "<gpx>edited-$moveFails</gpx>")), emitted)
      aside.deleteRecursively()
    }
  }

  @Test
  fun aGivenUpRouteQueuedAgainStartsWithFreshLedgerCounts() {
    queue(a, 1)
    blockTheMove()
    closeAs(CloseReason.STORE_FAILED, a)
    emitted.clear()
    queue(a, 1)
    val item = ItemRef(ItemKind.ROUTE, a)
    link.events.closedWith(CloseInfo(CloseReason.STORE_FAILED, item, item))
    assertEquals(emptyList<Any>(), emitted)
    assertEquals(listOf(a), deliver().offered)
  }
}

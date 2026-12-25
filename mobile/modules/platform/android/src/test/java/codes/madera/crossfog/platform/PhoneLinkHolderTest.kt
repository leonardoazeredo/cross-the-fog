package codes.madera.crossfog.platform

import codes.madera.crossfog.link.ActivityOffer
import codes.madera.crossfog.link.SaveResult
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit
import javax.crypto.spec.SecretKeySpec
import kotlin.concurrent.thread
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Receivers stand for modules: a reload registers a new one, and the old one leaves late or never. */
class PhoneLinkHolderTest {
  @get:Rule val tmp = TemporaryFolder()

  private val key = SecretKeySpec(ByteArray(32) { 7 }, "AES")
  private val a = "0b6b7a6e-4a53-4d6e-9a53-1f3f1d3a0001"
  private val b = "0b6b7a6e-4a53-4d6e-9a53-1f3f1d3a0002"
  private val logged = mutableListOf<String>()
  private val holder = PhoneLinkHolder { logged += it }
  private var deleteFails = false

  private val staging by lazy { StagingStore(File(tmp.root, "staging"), key, StoreKind.STAGING, {}) }
  private val outbox by lazy {
    StagingStore(File(tmp.root, "outbox"), key, StoreKind.OUTBOX, {}, delete = { !deleteFails && it.delete() })
  }

  private fun make(emit: LinkEmit) =
    PhoneLink(staging, outbox, File(tmp.root, "link"), {}, noIdentity(), {}, onPairing = {}, onUnpair = {}, emit = emit)

  private class Receiver : LinkEmit {
    val names = mutableListOf<String>()

    override fun invoke(name: String, payload: Map<String, Any?>) {
      names += name
    }
  }

  private fun activity(id: String) = ActivityOffer(id, null, "1", "<gpx/>")

  private fun routeJson(gpx: String, id: String = a) =
    """{"routeId":"$id","name":"Route","createdAt":"2026-11-16T10:00:00Z","gpx":"$gpx"}""".toByteArray()

  @Test
  fun aRouteQueuedAgainThroughTheNewerReceiversLinkSurvivesAPendingDelete() {
    holder.register(Receiver())
    val old = holder.link(::make)
    old.routes.queue(a, routeJson("<gpx>1</gpx>"))
    deleteFails = true
    assertTrue(old.routes.markDelivered(a, old.routes.nextQueued()!!.revision))
    holder.register(Receiver())
    holder.link(::make).routes.queue(a, routeJson("<gpx>2</gpx>"))
    deleteFails = false
    // Asked of the first link, as by a session that started before the reload.
    assertEquals("<gpx>2</gpx>", old.routes.nextQueued()?.gpx)
  }

  @Test
  fun afterAReloadOnlyTheNewReceiverHearsAndTheOldOnesLateLeavingDoesNotSilenceIt() {
    val old = Receiver()
    val new = Receiver()
    holder.register(old)
    val link = holder.link(::make)
    holder.register(new)
    link.sink.store(activity(a))
    holder.unregister(old)
    link.sink.store(activity(b))
    assertEquals(emptyList<String>(), old.names)
    assertEquals(listOf("activityStaged", "activityStaged"), new.names)
  }

  @Test
  fun aReceiverThatLeftHearsNothing() {
    val older = Receiver()
    val newer = Receiver()
    holder.register(older)
    holder.register(newer)
    holder.unregister(newer)
    holder.link(::make).sink.store(activity(a))
    assertEquals(emptyList<String>(), newer.names)
    assertEquals(listOf("activityStaged"), older.names)
    holder.unregister(older)
    holder.link(::make).sink.store(activity(b))
    assertEquals(listOf("activityStaged"), older.names)
  }

  @Test
  fun aReceiverThatThrowsStopsNeitherAStoredWalkNorADeliveredRoute() {
    holder.register { _, _ -> throw IllegalStateException("torn down") }
    val link = holder.link(::make)
    assertEquals(SaveResult.SAVED, link.sink.store(activity(a)))
    link.routes.queue(a, routeJson("<gpx/>"))
    assertTrue(link.routes.markDelivered(a, link.routes.nextQueued()!!.revision))
    assertEquals(List(2) { "link event dropped: IllegalStateException" }, logged)
  }

  @Test
  fun aReceiverMayUseTheLinkWhileItIsCalledAndGetsTheWholeEvent() {
    val heard = mutableListOf<Pair<String, Map<String, Any?>>>()
    val held = mutableListOf<Boolean>()
    val links = mutableListOf<PhoneLink>()
    holder.register { name, payload ->
      heard += name to payload
      held += Thread.holdsLock(holder)
      links += holder.link(::make).also { it.routes.queue(b, routeJson("<gpx/>", b)) }
    }
    val link = holder.link(::make)
    link.routes.queue(a, routeJson("<gpx/>"))
    val revision = link.routes.nextQueued()!!.revision
    assertTrue(link.routes.markDelivered(a, revision))
    assertEquals(listOf("routeSaved" to mapOf<String, Any?>("routeId" to a, "revision" to revision)), heard)
    assertEquals(listOf(false), held)
    assertSame(link, links.single())
    assertEquals(b, link.routes.nextQueued()?.routeId)
    assertEquals(emptyList<String>(), logged)
  }

  // A session and the page can ask at the same moment; two links would each keep their own counts and pending deletes.
  @Test
  fun twoThreadsThatAskAtOnceGetTheSameLink() {
    var second: PhoneLink? = null
    lateinit var asking: Thread
    val first = holder.link { emit ->
      asking = thread { second = holder.link(::make) }
      // Limited: while the holder makes this link, the thread cannot finish before it is made.
      asking.join(1000)
      make(emit)
    }
    asking.join()
    assertSame(first, second)
  }

  @Test
  fun aLinkThatCouldNotBeMadeIsTriedAgain() {
    assertThrows(IOException::class.java) { holder.link { throw IOException("no key") } }
    val link = holder.link(::make)
    assertSame(link, holder.link(::make))
  }

  /** What a cancel asks, on the thread every other call of the module waits for. */
  @Test
  fun askingForTheLinkMakesNoneAndDoesNotWaitForOneBeingMade() {
    assertNull(holder.ifMade())
    val made = holder.link { emit ->
      var seen: PhoneLink? = null
      val asked = thread { seen = holder.ifMade() }
      asked.join(TimeUnit.SECONDS.toMillis(WAIT_S))
      assertFalse("waits for the link being made", asked.isAlive)
      assertNull(seen)
      make(emit)
    }
    assertSame(made, holder.ifMade())
  }
}

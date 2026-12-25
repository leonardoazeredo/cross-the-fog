package codes.madera.crossfog.platform

import codes.madera.crossfog.link.ActivityOffer
import codes.madera.crossfog.link.CloseInfo
import codes.madera.crossfog.link.CloseReason
import codes.madera.crossfog.link.ItemKind
import codes.madera.crossfog.link.ItemRef
import java.io.File
import java.security.KeyStoreException
import javax.crypto.spec.SecretKeySpec
import kotlin.concurrent.thread
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeFalse
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PhoneLinkTest {
  @get:Rule val tmp = TemporaryFolder()

  private val key = SecretKeySpec(ByteArray(32) { 7 }, "AES")
  private val a = "0b6b7a6e-4a53-4d6e-9a53-1f3f1d3a0001"
  private val emitted = mutableListOf<Pair<String, Map<String, Any?>>>()
  private val stores = StagingStores()

  private fun link(onEmit: () -> Unit = {}, identityPresent: () -> Boolean = { true }) = PhoneLink(
    staging = stores.forDir(File(tmp.root, "staging"), StoreKind.STAGING, { key }, {}),
    outbox = stores.forDir(File(tmp.root, "outbox"), StoreKind.OUTBOX, { key }, {}),
    linkDir = File(tmp.root, "link"),
    syncDir = {},
    identity = noIdentity(identityPresent),
    log = {},
    onPairing = {},
    onUnpair = {},
  ) { name, payload ->
    emitted += name to payload
    onEmit()
  }

  private fun routeJson(gpx: String = "<gpx/>") =
    """{"routeId":"$a","name":"Route","createdAt":"2026-11-16T10:00:00Z","gpx":"$gpx"}""".toByteArray()

  @Test
  fun aStagedActivityIsAnnouncedUnderItsEventName() {
    link().sink.store(ActivityOffer(a, null, "1", "<gpx/>"))
    assertEquals(listOf("activityStaged" to mapOf<String, Any?>("activityId" to a)), emitted)
  }

  @Test
  fun aDeliveredRouteIsAnnouncedWithTheRevisionTheWatchSaved() {
    val l = link()
    l.routes.queue(a, routeJson())
    val route = l.routes.nextQueued()!!
    l.routes.markDelivered(a, route.revision)
    assertEquals(listOf("routeSaved" to mapOf<String, Any?>("routeId" to a, "revision" to route.revision)), emitted)
  }

  @Test
  fun aRouteSetAsideIsAnnouncedWithItsId() {
    val l = link()
    l.routes.queue(a, routeJson())
    val revision = l.routes.nextQueued()!!.revision
    repeat(3) {
      l.events.closedWith(CloseInfo(CloseReason.STORE_FAILED, ItemRef(ItemKind.ROUTE, a), ItemRef(ItemKind.ROUTE, a)))
    }
    assertEquals(listOf("routeSetAside" to mapOf<String, Any?>("routeId" to a, "revision" to revision)), emitted)
  }

  @Test
  fun aRouteSetAsideThatCouldNotBeOpenedIsAnnouncedWithoutARevision() {
    val l = link()
    File(tmp.root, "outbox").mkdirs()
    stores.forDir(File(tmp.root, "outbox"), StoreKind.OUTBOX, { key }, {}).stage(a, "not json".toByteArray())
    repeat(3) {
      l.events.closedWith(CloseInfo(CloseReason.STORE_FAILED, ItemRef(ItemKind.ROUTE, a), ItemRef(ItemKind.ROUTE, a)))
    }
    assertEquals(listOf("routeSetAside" to mapOf<String, Any?>("routeId" to a)), emitted)
  }

  @Test
  fun theLedgerAndThePinSurviveANewInstance() {
    val first = link()
    first.routes.queue(a, routeJson())
    repeat(3) { first.events.closedWith(CloseInfo(CloseReason.TIMEOUT, null, ItemRef(ItemKind.ROUTE, a))) }
    FilePinStore(File(tmp.root, "link"), {}).put(ByteArray(32) { 1 })
    val second = link()
    assertTrue(second.state.status().paired)
    val b = "0b6b7a6e-4a53-4d6e-9a53-1f3f1d3a0002"
    second.routes.queue(b, routeJson().decodeToString().replace(a, b).toByteArray())
    File(tmp.root, "outbox/$a.bin").setLastModified(1_000_000)
    File(tmp.root, "outbox/$b.bin").setLastModified(2_000_000)
    // the restart remembered a's demotion, so b is offered first although a is older
    assertEquals(b, second.routes.nextQueued()!!.routeId)
  }

  @Test
  fun unpairingIsAnnouncedAsALinkStatus() {
    val l = link()
    FilePinStore(File(tmp.root, "link"), {}).put(ByteArray(32) { 1 })
    l.state.unpair()
    assertEquals(listOf("linkStatus" to mapOf<String, Any?>("paired" to false, "reachable" to false)), emitted)
  }

  @Test
  fun aFreshLinkIsNotPairedAndNothingIsReachable() {
    val status = link().state.status()
    assertFalse(status.paired)
    assertFalse(status.reachable)
  }

  private val pin = ByteArray(32) { 1 }
  private val notPaired = "linkStatus" to mapOf<String, Any?>("paired" to false, "reachable" to false)

  /** A paired link whose status hears [first] when it asks for the key, and [second] when it asks again. */
  private fun pairedLink(first: (PhoneLink) -> Boolean, second: (PhoneLink) -> Boolean): PhoneLink {
    lateinit var l: PhoneLink
    var asked = 0
    l = link { if (asked++ == 0) first(l) else second(l) }
    l.pins.put(pin)
    return l
  }

  @Test
  fun theSamePinStoredAgainAfterTheKeyReadAsGoneStays() {
    val l = pairedLink(first = { it.pins.put(pin); false }, second = { true })
    assertTrue(l.state.status().paired)
    assertArrayEquals(pin, l.pins.get())
    assertEquals(emptyList<Any>(), emitted)
  }

  @Test
  fun aKeystoreThatFailsOnTheSecondQuestionKeepsThePinAndReadsAsNotPaired() {
    val l = pairedLink(first = { false }, second = { throw KeyStoreException("busy") })
    assertFalse(l.state.status().paired)
    assertArrayEquals(pin, l.pins.get())
    assertEquals(emptyList<Any>(), emitted)
  }

  @Test
  fun aPinStoredWhileAStaleOneIsBeingClearedStays() {
    val later = ByteArray(32) { 2 }
    var pairing: Thread? = null
    val l = pairedLink(
      first = { false },
      second = { link ->
        // Limited, because the store lets the new pin in only once the old one is cleared.
        pairing = thread { link.pins.put(later) }.apply { join(1000) }
        false
      },
    )
    assertFalse(l.state.status().paired)
    pairing!!.join()
    assertArrayEquals(later, l.pins.get())
  }

  @Test
  fun aPinRemovedWhileTheStatusAsksForTheKeyReadsAsNotPairedAndIsNotAnnounced() {
    val l = pairedLink(first = { it.pins.clear(); false }, second = { true })
    assertFalse(l.state.status().paired)
    assertEquals(emptyList<Any>(), emitted)
  }

  @Test
  fun aStalePinIsAnnouncedOutsideThePinStoresMonitor() {
    lateinit var l: PhoneLink
    val held = mutableListOf<Boolean>()
    l = link(onEmit = { held += Thread.holdsLock(l.pins) }) { false }
    l.pins.put(pin)
    l.state.status()
    assertEquals(listOf(notPaired), emitted)
    assertEquals(listOf(false), held)
  }

  @Test
  fun aStalePinThatCannotBeClearedStaysAndReadsAsNotPaired() {
    assumeFalse("root writes to any folder", System.getProperty("user.name") == "root")
    val l = link { false }
    l.pins.put(pin)
    val linkDir = File(tmp.root, "link")
    check(linkDir.setWritable(false))
    try {
      assertFalse(l.state.status().paired)
      assertArrayEquals(pin, l.pins.get())
      assertEquals(emptyList<Any>(), emitted)
    } finally {
      linkDir.setWritable(true)
    }
  }
}

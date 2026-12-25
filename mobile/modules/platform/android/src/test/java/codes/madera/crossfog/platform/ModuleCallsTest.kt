package codes.madera.crossfog.platform

import android.security.keystore.KeyPermanentlyInvalidatedException
import codes.madera.crossfog.link.PinStore
import codes.madera.crossfog.link.QrPayload
import expo.modules.kotlin.exception.CodedException
import java.io.File
import java.io.IOException
import java.security.UnrecoverableKeyException
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import javax.crypto.spec.SecretKeySpec
import kotlin.concurrent.thread
import kotlin.concurrent.withLock
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Which code JS gets from the module's calls, through the functions the module itself calls. */
class ModuleCallsTest {
  @get:Rule val tmp = TemporaryFolder()

  private val a = "0b6b7a6e-4a53-4d6e-9a53-1f3f1d3a0001"
  private val logged = mutableListOf<String>()
  private val log: (String) -> Unit = { logged += it }
  private val qr = QrPayload(ByteArray(32) { 1 }, ByteArray(16) { 2 }, "rfcomm").encode()

  private val noPin = object : PinStore {
    override fun get(): ByteArray? = null

    override fun put(pin: ByteArray) = Unit

    override fun clear() = Unit

    override fun clearIfStale(keyIsGone: () -> Boolean) = false
  }

  /** Checks that [call] fails with [code] and logs [line], and that the failure repeats nothing of what was thrown. */
  private fun assertCode(name: String, code: String, line: String, call: () -> Unit) {
    logged.clear()
    val failure = runCatching(call).exceptionOrNull()
    assertTrue("$name: $failure", failure is CodedException)
    assertEquals(name, code, (failure as CodedException).code)
    assertNull(name, failure.cause)
    assertFalse(name, failure.message!!.contains(a))
    assertEquals(name, listOf(line), logged)
  }

  /** The calls that build the link, for a link whose making throws [e]. */
  private fun linkCalls(e: Exception) = mapOf<String, () -> Unit>(
    "status" to { statusCall(log) { throw e } },
    "pair" to { runBlocking { pairWatchCall(log, { throw e }, qr) } },
    "unpair" to { unpairCall(log) { throw e } },
  )

  @Test
  fun aStagingKeyThatCannotBeUsedHasItsCodeFromTheCallsThatBuildTheLink() {
    for (e in listOf(UnrecoverableKeyException(a), KeyPermanentlyInvalidatedException(a))) {
      for ((name, call) in linkCalls(e)) {
        assertCode(name, "ERR_STAGING_KEY_UNUSABLE", "staging key cannot be used: ${e.javaClass.simpleName}", call)
      }
    }
  }

  private fun queueRoute(phone: ListeningEnd) =
    queueRouteCall(log, { phone.link }, phone.listening, """{"routeId":"$a","name":"Route","createdAt":"2026-11-16T10:00:00Z","gpx":"<gpx/>"}""")

  /**
   * An open session looks at the queue when it is woken, so the route has to be there by then. A wake waits for the lock that
   * is held here.
   */
  @Test
  fun aSessionIsWokenOnceTheRouteIsStoredAndNotForOneThatIsNot() = ListeningEnd(tmp.root).use { phone ->
    val lock = phone.listening.lock
    fun queueing() = FutureTask { queueRoute(phone) }.also { thread(block = it::run) }
    val stored = lock.withLock {
      queueing().also {
        eventually("the wake") { lock.hasQueuedThreads() }
        assertTrue("woken before the store", phone.isQueued(a))
      }
    }
    stored.get(WAIT_S, TimeUnit.SECONDS)
    phone.onSync = { throw IOException(a) }
    lock.withLock {
      assertCode("queueRoute", "ERR_STORAGE", "staging store failed: IOException") {
        try {
          queueing().get(WAIT_S, TimeUnit.SECONDS)
        } catch (e: ExecutionException) {
          throw e.cause!!
        }
      }
    }
  }

  @Test
  fun aRouteThatIsQueuedGoesOutInTheSessionThatIsOpen() = ListeningEnd(tmp.root).use { phone ->
    phone.listen()
    val stores = WatchStores()
    phone.servedWatch("0b6b7a6e-4a53-4d6e-9a53-1f3f1d3a0003", stores)
    queueRoute(phone)
    phone.event("routeSaved", a)
    assertEquals(listOf(a), stores.saved.toList())
  }

  @Test
  fun aLinkThatTheDiskKeepsFromBeingMadeIsAStorageFailure() {
    for ((name, call) in linkCalls(IOException("/data/$a"))) {
      assertCode(name, "ERR_STORAGE", "staging store failed: IOException", call)
    }
  }

  @Test
  fun aStatusThatDoesNotFailSaysWhatIsStored() {
    assertEquals(mapOf("paired" to false, "reachable" to false), statusCall(log) { LinkState(noPin) })
    val pinned = object : PinStore by noPin {
      override fun get() = ByteArray(32)
    }
    assertEquals(mapOf("paired" to true, "reachable" to false), statusCall(log) { LinkState(pinned) })
    assertEquals(emptyList<String>(), logged)
  }

  /** The call goes through the link, so that who listens is told. */
  @Test
  fun anUnpairClearsThePinAndTellsWhoListens() {
    var unpairs = 0
    val stores = StagingStores()
    val key = SecretKeySpec(ByteArray(32) { 7 }, "AES")
    val link = PhoneLink(
      staging = stores.forDir(File(tmp.root, "staging"), StoreKind.STAGING, { key }, {}),
      outbox = stores.forDir(File(tmp.root, "outbox"), StoreKind.OUTBOX, { key }, {}),
      linkDir = File(tmp.root, "link"),
      syncDir = {},
      identity = noIdentity { true },
      log = log,
      onPairing = {},
      onUnpair = { unpairs++ },
    ) { _, _ -> }
    link.pins.put(ByteArray(32) { 1 })
    unpairCall(log) { link }
    assertNull(link.pins.get())
    assertEquals(1, unpairs)
  }

  @Test
  fun whatIsNoStagingFailureLeavesAsItself() {
    val thrown = IllegalStateException("bug")
    assertSame(thrown, runCatching { coded(log) { throw thrown } }.exceptionOrNull())
    assertEquals(emptyList<String>(), logged)
  }

  @Test
  fun aFolderThatCannotBeListedIsAStorageFailureFromEveryCallThatListsOne() {
    // A plain file where the folder belongs.
    val dir = File(tmp.root, a).apply { writeText("x") }
    val store = { StagingStore(dir, SecretKeySpec(ByteArray(32) { 7 }, "AES"), StoreKind.STAGING, {}) }
    val calls = mapOf<String, () -> Unit>(
      "pendingActivities" to { pendingActivitiesCall(log, dir, store) },
      "unreadableActivities" to { unreadableActivitiesCall(log, dir, store) },
      "discardUnreadableRoutes" to { discardUnreadableRoutesCall(log, store) },
    )
    for ((name, call) in calls) assertCode(name, "ERR_STORAGE", "staging store failed: IOException", call)
  }
}

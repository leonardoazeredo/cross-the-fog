package codes.madera.crossfog.platform

import android.security.keystore.KeyPermanentlyInvalidatedException
import codes.madera.crossfog.link.PinStore
import codes.madera.crossfog.link.QrPayload
import expo.modules.kotlin.exception.CodedException
import java.io.File
import java.io.IOException
import java.security.UnrecoverableKeyException
import javax.crypto.spec.SecretKeySpec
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

  /** The two calls that build the link, for a link whose making throws [e]. */
  private fun linkCalls(e: Exception) = mapOf<String, () -> Unit>(
    "status" to { statusCall(log) { throw e } },
    "pair" to { runBlocking { pairWatchCall(log, { throw e }, qr) } },
  )

  @Test
  fun aStagingKeyThatCannotBeUsedHasItsCodeFromTheCallsThatBuildTheLink() {
    for (e in listOf(UnrecoverableKeyException(a), KeyPermanentlyInvalidatedException(a))) {
      for ((name, call) in linkCalls(e)) {
        assertCode(name, "ERR_STAGING_KEY_UNUSABLE", "staging key cannot be used: ${e.javaClass.simpleName}", call)
      }
    }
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

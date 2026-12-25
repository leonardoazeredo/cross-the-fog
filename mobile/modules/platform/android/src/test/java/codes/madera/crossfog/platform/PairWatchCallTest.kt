package codes.madera.crossfog.platform

import expo.modules.kotlin.exception.CodedException
import java.io.File
import java.net.ConnectException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** What the page gets from `pair`, and what becomes of the pairing when the page goes away. */
class PairWatchCallTest {
  @get:Rule val tmp: TemporaryFolder = TemporaryFolder()

  private val logged = CopyOnWriteArrayList<String>()
  private val log: (String) -> Unit = { logged += it }

  private fun failureOf(pair: StartPairing, qr: String = "") =
    runCatching { runBlocking { pairWatchCall(log, { pair }, qr) } }.exceptionOrNull()

  private fun assertAnswer(code: String, text: String, failure: Throwable?) {
    assertEquals(code, (failure as CodedException).code)
    assertEquals(code, text, failure.message)
    assertNull(code, failure.cause)
  }

  @Test
  fun everyKindLeavesWithItsCodeAFixedTextAndNoCause() {
    val answers = mapOf(
      PairFailureKind.INVALID_QR to ("ERR_INVALID_QR" to "invalid pairing code"),
      PairFailureKind.NO_TRANSPORT to ("ERR_NO_TRANSPORT" to "no transport"),
      PairFailureKind.BUSY to ("ERR_PAIR_BUSY" to "a pairing is running"),
      PairFailureKind.UNREACHABLE to ("ERR_PAIR_UNREACHABLE" to "the watch cannot be reached"),
      PairFailureKind.REFUSED to ("ERR_PAIR_REFUSED" to "the watch refused the code"),
      PairFailureKind.WRONG_WATCH to ("ERR_PAIR_WRONG_WATCH" to "not the watch of this code"),
      PairFailureKind.TIMEOUT to ("ERR_PAIR_TIMEOUT" to "the watch did not answer in time"),
      PairFailureKind.CANCELLED to ("ERR_PAIR_CANCELLED" to "the pairing was cancelled"),
      PairFailureKind.FAILED to ("ERR_PAIR_FAILED" to "the pairing failed"),
    )
    assertEquals(PairFailureKind.entries.toSet(), answers.keys)
    // The outcome is there before the call begins to wait for it.
    for ((kind, answer) in answers) assertAnswer(answer.first, answer.second, failureOf({ _, onOutcome -> onOutcome(kind) }))
    assertNull(failureOf({ _, onOutcome -> onOutcome(null) }))
    assertEquals(emptyList<String>(), logged.toList())
  }

  @Test
  fun whatIsNotKnownIsFailedAndSaysNothingOfWhatWasThrown() {
    val address = "failed to connect to /127.0.0.1 (port 40000)"
    for (thrown in listOf(ConnectException(address), IllegalStateException(address), OutOfMemoryError(address))) {
      logged.clear()
      assertAnswer("ERR_PAIR_FAILED", "the pairing failed", failureOf({ _, _ -> throw thrown }))
      assertEquals(listOf("pairing: ${thrown.javaClass.simpleName}"), logged.toList())
    }
  }

  @Test
  fun aLinkThatCannotBeMadeForAReasonNotKnownIsFailedToo() {
    val failure = runCatching { runBlocking { pairWatchCall(log, { throw IllegalStateException("/data/x") }, "") } }.exceptionOrNull()
    assertAnswer("ERR_PAIR_FAILED", "the pairing failed", failure)
    assertEquals(listOf("pairing: IllegalStateException"), logged.toList())
  }

  @Test
  fun aConnectErrorsAddressDoesNotReachThePage() {
    PhoneEnd(tmp.newFolder()).use { phone ->
      PairingWatch().use { watch ->
        phone.onConnect = { throw ConnectException("failed to connect to /127.0.0.1 (port ${watch.port})") }
        assertAnswer("ERR_PAIR_UNREACHABLE", "the watch cannot be reached", failureOf(phone.pairing::pair, watch.qr))
      }
    }
  }

  @Test
  fun thePairingDoesNotHoldTheCallersThread() = runBlocking {
    val caller = Thread.currentThread()
    var pairedOn: Thread? = null
    pairWatchCall(log, { { _, onOutcome -> pairedOn = Thread.currentThread(); onOutcome(null) } }, "")
    assertNotSame(caller, pairedOn)
  }

  /** The page's own scope, as the module's calls run in it: a reload cancels it. */
  private inner class Page(private val holder: PhoneLinkHolder, name: String, private val said: MutableList<String>) {
    private val scope = CoroutineScope(Job() + Dispatchers.Default)
    private val receiver: LinkEmit = { event, payload -> said += "$name $event ${payload["paired"]}" }

    init {
      holder.register(receiver)
    }

    fun pair(link: () -> PhoneLink, qr: String) = scope.async { pairWatchCall(log, { link().pairing::pair }, qr) }

    fun goAway() {
      holder.unregister(receiver)
      scope.coroutineContext[Job]!!.cancel()
    }
  }

  /** Reloads the page at the moment [hold] gives, and expects the pairing to end by itself and to tell the new page. */
  private fun reload(waiting: Boolean, hold: (PairingWatch, meet: () -> Unit) -> Unit = { _, _ -> }, onKey: (() -> Unit) -> Unit = {}) {
    val said = CopyOnWriteArrayList<String>()
    val reached = CountDownLatch(1)
    val goOn = CountDownLatch(1)
    val meet = {
      reached.countDown()
      goOn.within("the reload")
    }
    val holder = PhoneLinkHolder(log)
    val key = SecretKeySpec(ByteArray(32) { 7 }, "AES")
    val dir = tmp.newFolder()
    val link = {
      holder.link { emit ->
        val identity = LinkIdentity({ true }, load = { onKey(meet).let { PairingKeys.phone } }, make = { error("there is a key") }, replace = { error("there is a key") })
        PhoneLink(
          StagingStore(File(dir, "staging"), key, StoreKind.STAGING, {}), StagingStore(File(dir, "outbox"), key, StoreKind.OUTBOX, {}),
          File(dir, "link"), {}, identity, log, onPairing = {}, onUnpair = {}, emit = emit,
        )
      }
    }
    PairingWatch().use { watch ->
      hold(watch, meet)
      val old = Page(holder, "old", said)
      val call = old.pair(link, watch.qr)
      reached.within("the held step")
      val new = Page(holder, "new", said)
      old.goAway()
      // Only the wait can be left early: a start that was begun is finished.
      if (waiting) eventually("the end of the old page's call") { call.isCompleted }
      goOn.countDown()
      eventually("the new page's event") { said.isNotEmpty() }
      runBlocking { call.join() }
      assertTrue("the old page's call", call.isCancelled)
      assertEquals(listOf("new linkStatus true"), said.toList())
      assertTrue(link().state.status().paired)
      PhoneEnd.noLinkThreads()
      new.goAway()
    }
    assertEquals(emptyList<String>(), logged.toList())
  }

  @Test
  fun aReloadWhileThePairingWaitsForTheWatchLeavesItRunning() = reload(waiting = true, hold = { watch, meet -> watch.beforeStore = meet })

  @Test
  fun aReloadWhileThePairingStartsLeavesItRunning() = reload(waiting = false, onKey = { it() })
}

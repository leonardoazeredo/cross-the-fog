package codes.madera.crossfog.platform

import expo.modules.kotlin.exception.CodedException
import java.io.File
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

// The module's link status, pairing, unpairing and listing calls, and the wrappers that give a failure its code. They are outside
// PlatformModule, and take the log as an argument, so that a JVM test sees which code a failure gets.

internal fun statusCall(log: (String) -> Unit, state: () -> LinkState): Map<String, Any?> = coded(log) {
  val status = state().status()
  mapOf("paired" to status.paired, "reachable" to status.reachable)
}

/** Through [LinkState], so that who listens for the watch is told. */
internal fun unpairCall(log: (String) -> Unit, link: () -> PhoneLink) = coded(log) { link().state.unpair() }

/** [PhonePairing.pair]. */
internal typealias StartPairing = (qr: String, onOutcome: (PairFailureKind?) -> Unit) -> Unit

/**
 * Pairs with the watch whose code is [qr]; returns when paired, else throws the failure's code with its fixed text and no
 * cause, since a connect error's text holds the watch's address. Off the caller's thread, because every other call of the
 * module waits for that one.
 *
 * A page reload cancels the caller. All that the pairing needs of it is in the one block, which has no suspension point:
 * the pairing then runs on by itself. The page that is there hears a status at its end only if the pin store was asked to
 * write; a pairing that ended before that ends in silence, though it may have announced at its start that an old pin whose
 * key is gone was cleared.
 *
 * @param pair makes the link.
 */
internal suspend fun pairWatchCall(log: (String) -> Unit, pair: () -> StartPairing, qr: String) {
  // Takes the outcome also before anyone waits for it, and after nobody does any more.
  val outcome = CompletableDeferred<PairFailureKind?>()
  withContext(Dispatchers.IO) {
    try {
      // Only the making of the link is a staging call: in `coded` a connect error would read as a storage failure.
      coded(log, pair)(qr) { outcome.complete(it) }
    } catch (e: CodedException) {
      throw e
    } catch (t: Throwable) {
      log("pairing: ${t.javaClass.simpleName}")
      outcome.complete(PairFailureKind.FAILED)
    }
  }
  outcome.await()?.let { throw CodedException(it.code, it.text, null) }
}

internal fun pendingActivitiesCall(log: (String) -> Unit, dir: File, store: () -> StagingStore): List<Map<String, Any?>> =
  coded(log) { readStagedActivities(dir, store).readable.map { it.summary() } }

internal fun unreadableActivitiesCall(log: (String) -> Unit, dir: File, store: () -> StagingStore): Int {
  val unreadable = coded(log) { readStagedActivities(dir, store).unreadable }
  // Fixed text: nothing of an item reaches the log.
  if (unreadable > 0) log("staged items that cannot be read: $unreadable")
  return unreadable
}

internal fun discardUnreadableRoutesCall(log: (String) -> Unit, store: () -> StagingStore): Int {
  val removed = coded(log) { discardUnreadableRoutes(store, report = log) }
  // Fixed text: nothing of a route reaches the log.
  if (removed > 0) log("outbox routes that could not be read were removed: $removed")
  return removed
}

/** Wakes [listening] after the store, or an open session could look at the queue too early. */
internal fun queueRouteCall(log: (String) -> Unit, link: () -> PhoneLink, listening: PhoneListening, routeJson: String) {
  coded(log) {
    val bytes = routeJson.toByteArray(Charsets.UTF_8)
    link().routes.queue(Frames.parseRouteOffer(bytes).routeId, bytes)
  }
  listening.wake()
}

internal inline fun <T> coded(log: (String) -> Unit, block: () -> T): T =
  try {
    block()
  } catch (e: Exception) {
    val failure = stagingCallFailure(e) ?: throw e
    // No cause for a storage failure: a FileNotFoundException names the file, and so the id; nor for
    // an unusable key, whose provider exception may name the alias. Only the class is logged.
    val quiet = failure.code == STORAGE || failure.code == STAGING_KEY_UNUSABLE
    if (failure.code == STORAGE) log("staging store failed: ${e.javaClass.simpleName}")
    if (failure.code == STAGING_KEY_UNUSABLE) log("staging key cannot be used: ${e.javaClass.simpleName}")
    throw CodedException(failure.code, failure.message, if (quiet) null else e)
  }

package codes.madera.crossfog.platform

import expo.modules.kotlin.exception.CodedException
import java.io.File

// The module's link status, pairing and listing calls, and the wrappers that give a failure its code. They are outside
// PlatformModule, and take the log as an argument, so that a JVM test sees which code a failure gets.

internal fun statusCall(log: (String) -> Unit, state: () -> LinkState): Map<String, Any?> = coded(log) {
  val status = state().status()
  mapOf("paired" to status.paired, "reachable" to status.reachable)
}

// Only the making of the link is a staging call: an IOException of the pairing itself is the transport's, and in
// `coded` it would read as a storage failure.
internal fun pairWatchCall(log: (String) -> Unit, state: () -> LinkState, qr: String) {
  val made = coded(log) { state() }
  pairCall { made.pair(qr) }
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

private inline fun <T> pairCall(block: () -> T): T =
  try {
    block()
  } catch (e: Exception) {
    val failure = pairCallFailure(e) ?: throw e
    throw CodedException(failure.code, failure.message, null)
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

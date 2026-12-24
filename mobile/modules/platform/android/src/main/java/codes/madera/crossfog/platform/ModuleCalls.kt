package codes.madera.crossfog.platform

import expo.modules.kotlin.exception.CodedException
import java.io.File

// The bodies of the module's link and staging calls that have a code of their own to give. They are outside
// PlatformModule, and take the log as an argument, so that JVM tests see which code a failure gets.

internal fun statusCall(log: (String) -> Unit, state: () -> LinkState): Map<String, Any?> {
  val status = state().status()
  return mapOf("paired" to status.paired, "reachable" to status.reachable)
}

internal fun pairWatchCall(log: (String) -> Unit, state: () -> LinkState, qr: String) =
  pairCall { state().pair(qr) }

internal fun pendingActivitiesCall(log: (String) -> Unit, dir: File, store: () -> StagingStore): List<Map<String, Any?>> =
  readStagedActivities(dir, store).readable.map { it.summary() }

internal fun unreadableActivitiesCall(log: (String) -> Unit, dir: File, store: () -> StagingStore): Int {
  val unreadable = readStagedActivities(dir, store).unreadable
  // Fixed text: nothing of an item reaches the log.
  if (unreadable > 0) log("staged items that cannot be read: $unreadable")
  return unreadable
}

internal fun discardUnreadableRoutesCall(log: (String) -> Unit, store: () -> StagingStore): Int {
  val removed = discardUnreadableRoutes(store, log)
  // Fixed text: nothing of a route reaches the log.
  if (removed > 0) log("outbox routes that could not be opened were removed: $removed")
  return removed
}

internal inline fun <T> pairCall(block: () -> T): T =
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

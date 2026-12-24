package codes.madera.crossfog.platform

import java.io.IOException
import java.security.GeneralSecurityException

/**
 * Removes the outbox routes that cannot be opened and returns how many it removed. A route is lost
 * when it fails to authenticate (every one sealed before a lost staging alias does), does not parse,
 * does not match its file name, or cannot be read or looked up now (`IOException`: an oversized file, one
 * the disk does not give, a folder that cannot be searched), even if it might read later; the page
 * tells the user to send it again, which a stuck file would only fail on at every drain.
 *
 * The store's monitor is held from the listing to the last delete, so a route queued again meanwhile is
 * not deleted on what was read of the old copy. [read] is a parameter so a test can queue one right after a read.
 *
 * An unusable staging entry (`UnrecoverableKeyException`, `KeyPermanentlyInvalidatedException`) is not
 * a lost alias: nothing can be read, so no route is known to be lost, and the call keeps every file
 * and counts nothing. Any other Keystore failure propagates.
 */
internal fun discardUnreadableRoutes(
  open: () -> StagingStore,
  read: (StagingStore, String) -> ByteArray? = StagingStore::read,
  report: (String) -> Unit,
): Int {
  val store = try {
    open()
  } catch (e: GeneralSecurityException) {
    if (!isUnusableKey(e)) throw e
    return 0
  }
  return synchronized(store) { discardUnreadableRoutes(store.list(), { read(store, it) }, store::release, report) }
}

internal fun discardUnreadableRoutes(
  ids: List<String>,
  read: (String) -> ByteArray?,
  release: (String) -> Unit,
  report: (String) -> Unit,
): Int {
  val lost = mutableListOf<String>()
  for (id in ids) {
    val readable = try {
      read(id)?.let { Frames.parseRouteOffer(it) }?.let { it.routeId == id }
    } catch (e: FrameException) {
      false
    } catch (e: IOException) {
      false
    } catch (e: GeneralSecurityException) {
      // The key is first used here, so an invalidated one shows mid-listing: what was judged lost
      // before it may only have been unreadable because of it, so nothing is removed.
      if (!isUnusableKey(e)) throw e
      return 0
    }
    // Null: the item is gone already, which is not a loss.
    if (readable == false) lost += id
  }
  var removed = 0
  for (id in lost) {
    try {
      release(id)
      removed++
    } catch (e: Exception) {
      // Not counted: the file is still there, so the drain that removes it counts it. Only the class
      // is reported, since a message can name the file.
      report("could not delete an unreadable outbox item: ${e.javaClass.simpleName}")
    }
  }
  return removed
}

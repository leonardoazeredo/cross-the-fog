package codes.madera.crossfog.platform

import expo.modules.kotlin.exception.CodedException
import expo.modules.kotlin.exception.Exceptions
import java.util.concurrent.atomic.AtomicInteger

/** Below 0x10000, where the codes that Expo's activity result contracts draw begin. */
internal val SAVE_AS_REQUESTS = 0x5A00..0x5AFF

// For the process, not the module: the answer to an earlier module's dialog must not fit a start of this one.
private val saveAsStarts = AtomicInteger()

/**
 * The one "save as" that waits for the system dialog. Held here because Expo's contracts drop the waiting call when
 * Android makes the activity again under the dialog. No Android types, so that JVM tests reach it.
 */
internal class SaveAsRequest {
  // Each start has its own code, so that the late answer to an earlier dialog is not taken for this one.
  private class Waiting(val code: Int, val done: (Result<String?>) -> Unit)

  private var waiting: Waiting? = null

  /**
   * [done] is called at most once; [launch] shows the dialog, with the code to start it with. A second start while one
   * waits shows none. Android keeps no receiver for a start from a finishing activity and says nothing about it, so
   * when [screenEnds] there is no start.
   */
  fun start(done: (Result<String?>) -> Unit, screenEnds: () -> Boolean, launch: (Int) -> Unit) {
    val own = Waiting(SAVE_AS_REQUESTS.first + saveAsStarts.getAndIncrement().mod(SAVE_AS_REQUESTS.count()), done)
    // Kept before the launch, so that no answer can come before there is someone to take it.
    val kept = synchronized(this) { (waiting == null).also { if (it) waiting = own } }
    if (!kept) {
      done(Result.failure(CodedException("ERR_SAVE_AS_BUSY", "a save dialog is already open", null)))
      return
    }
    try {
      if (screenEnds()) throw Exceptions.MissingActivity()
      launch(own.code)
    } catch (e: Throwable) {
      // Errors too: a slot left taken would refuse every save until the process ends.
      // Only the own one: a throw after the answer must not take the request that came next.
      take { it === own }?.done?.invoke(Result.failure(e))
    }
  }

  /** [document] is null when the picker gives none; so is the answer when the user backs out. */
  fun answer(requestCode: Int, ok: Boolean, document: String?) {
    take { it.code == requestCode }?.done?.invoke(Result.success(if (ok) document else null))
  }

  /**
   * A finishing activity gets no answer, not even a cancel, so the wait fails here. One made again gets it. The app has
   * one React activity, so the one destroyed is the one that asked.
   */
  fun activityDestroyed(finishing: Boolean) {
    if (!finishing) return
    take { true }?.done?.invoke(
      Result.failure(CodedException("ERR_SAVE_AS_LOST", "the screen closed under the save dialog", null)),
    )
  }

  private fun take(match: (Waiting) -> Boolean): Waiting? =
    synchronized(this) { waiting?.takeIf(match)?.also { waiting = null } }
}

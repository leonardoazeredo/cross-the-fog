package codes.madera.crossfog.platform

import expo.modules.kotlin.exception.CodedException

/** Below 0x10000, where the codes that Expo's activity result contracts draw begin. */
internal const val SAVE_AS_REQUEST = 0x5A7E

/**
 * The one "save as" that waits for the system dialog. Held here because Expo's contracts drop the waiting call when
 * Android makes the activity again under the dialog. No Android types, so that JVM tests reach it.
 */
internal class SaveAsRequest {
  private var waiting: ((Result<String?>) -> Unit)? = null

  /** [done] is called at most once; [launch] shows the dialog. A second start while one waits shows none. */
  fun start(done: (Result<String?>) -> Unit, launch: () -> Unit) {
    // Kept before the launch, so that no answer can come before there is someone to take it.
    val kept = synchronized(this) { (waiting == null).also { if (it) waiting = done } }
    if (!kept) {
      done(Result.failure(CodedException("ERR_SAVE_AS_BUSY", "a save dialog is already open", null)))
      return
    }
    try {
      launch()
    } catch (e: Exception) {
      take(done)?.invoke(Result.failure(e))
    }
  }

  /** [document] is null when the picker gives none; so is the answer when the user backs out. */
  fun answer(requestCode: Int, ok: Boolean, document: String?) {
    if (requestCode != SAVE_AS_REQUEST) return
    take()?.invoke(Result.success(if (ok) document else null))
  }

  /** For the module's end: the JavaScript that waits ends with it, so its promise is not settled. */
  fun drop() {
    take()
  }

  // [only] keeps a launch that throws after its answer from taking the request that came next.
  private fun take(only: ((Result<String?>) -> Unit)? = null) = synchronized(this) {
    waiting?.takeIf { only == null || it === only }?.also { waiting = null }
  }
}

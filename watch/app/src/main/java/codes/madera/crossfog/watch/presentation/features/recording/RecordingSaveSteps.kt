package codes.madera.crossfog.watch.presentation.features.recording

import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/**
 * Writes the recording and does what follows. Only [write] can fail the save: once it has returned the
 * GPX is on the watch, and a save reported as failed would be saved again as a second walk.
 * [clearDraft] runs as soon as the walk is written and queued, so that a kill soon after finds no draft.
 * It must not throw, since the walk is saved by then; it logs its own failure.
 * Answers whether the walk was queued for the phone. [readBack] gives the tokens of the line that says
 * the saved file was verified.
 */
@Suppress("LongParameterList")
internal suspend fun writeRecordingThenFollow(
    write: suspend () -> String?,
    queue: (sha256: String?) -> Boolean,
    afterQueue: () -> Unit,
    clearDraft: suspend () -> Unit,
    findPath: suspend () -> String,
    readBack: (path: String) -> String,
    showOnMap: suspend (path: String) -> Unit,
    log: (String) -> Unit,
): Boolean {
    currentCoroutineContext().ensureActive()
    // Nothing cancels a save today. Should something, it must not cut between the write and the clear: a GPX
    // left beside its draft comes back at the next start as a walk still running, and would be saved twice.
    val queued =
        withContext(NonCancellable) {
            val sha256 = write()
            val queued = saveStep("event=save_queue_failure", log) { queue(sha256) } == true
            saveStep("event=save_timing_failure", log) { afterQueue() }
            clearDraft()
            queued
        }
    val path = saveStep("event=save_path_failure", log) { findPath() } ?: return queued
    saveStep("event=saved_gpx_verify_failed", log) { log("event=saved_gpx_verified ${readBack(path)}") }
    saveStep("event=save_map_failure", log) { showOnMap(path) }
    return queued
}

/** What the screen and the phone hear of a saved walk; a sync request that fails does not undo it. */
internal suspend fun finishRecordingSave(
    requestSync: () -> Unit,
    showSaved: () -> Unit,
    log: (String) -> Unit,
) {
    saveStep("event=save_sync_failure", log) { requestSync() }
    showSaved()
}

// The class only: a message can hold the file name, and with it the user's title.
internal suspend inline fun <T> saveStep(
    failure: String,
    log: (String) -> Unit,
    step: () -> T,
): T? =
    runCatching(step)
        .onFailure { error ->
            // A cancelled save must still stop; only the step's own failure is swallowed.
            currentCoroutineContext().ensureActive()
            log("$failure error=${error.javaClass.simpleName}")
        }.getOrNull()

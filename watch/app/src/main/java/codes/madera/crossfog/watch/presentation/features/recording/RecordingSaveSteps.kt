package codes.madera.crossfog.watch.presentation.features.recording

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/**
 * Writes the recording and does what follows. Only [write] can fail the save: once it has returned the
 * GPX is on the watch, and a save reported as failed would be saved again as a second walk.
 * Answers whether the walk was queued for the phone. [readBack] gives the tokens of the line that says
 * the saved file was verified.
 */
@Suppress("LongParameterList")
internal suspend fun writeRecordingThenFollow(
    write: suspend () -> String?,
    queue: (sha256: String?) -> Boolean,
    afterQueue: () -> Unit,
    findPath: suspend () -> String,
    readBack: (path: String) -> String,
    showOnMap: suspend (path: String) -> Unit,
    log: (String) -> Unit,
): Boolean {
    val sha256 = write()
    val queued = saveStep("event=save_queue_failure", log) { queue(sha256) } == true
    saveStep("event=save_timing_failure", log) { afterQueue() }
    val path = saveStep("event=save_path_failure", log) { findPath() } ?: return queued
    saveStep("event=saved_gpx_verify_failed", log) { log("event=saved_gpx_verified ${readBack(path)}") }
    saveStep("event=save_map_failure", log) { showOnMap(path) }
    return queued
}

/** A sync request that fails must not leave the draft: it would come back as a running recording. */
internal suspend fun finishRecordingSave(
    requestSync: () -> Unit,
    showSaved: () -> Unit,
    clearDraft: suspend () -> Unit,
    log: (String) -> Unit,
) {
    saveStep("event=save_sync_failure", log) { requestSync() }
    showSaved()
    saveStep("event=draft_clear_failure reason=user_save", log) { clearDraft() }
}

// The class only: a message can hold the file name, and with it the user's title.
private suspend inline fun <T> saveStep(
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

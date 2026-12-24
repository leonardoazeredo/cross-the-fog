package codes.madera.crossfog.watch.presentation.features.recording

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

private const val VIEW_MODEL =
    "src/main/java/codes/madera/crossfog/watch/presentation/features/recording/TraceRecordingViewModel.kt"

class TraceRecordingDraftStoreTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun aDraftThatIsNotThereIsClearedWithoutAFailure() =
        runTest {
            TraceRecordingDraftStore(tmp.root).clear()
        }

    @Test
    fun aClearedDraftIsGone() =
        runTest {
            tmp.newFile("current.json")
            TraceRecordingDraftStore(tmp.root).clear()
            assertEquals(emptyList<String>(), tmp.root.list()!!.toList())
        }

    @Test
    fun aDraftThatStaysIsLoggedAndTheSaveStillEnds() =
        runTest {
            // A folder that is not empty stands in for a file that cannot be deleted.
            File(tmp.root, "current.json/in-the-way").mkdirs()
            tmp.newFile("current.json.tmp")
            tmp.newFile("current.gpx")
            var shown = false
            val logs = mutableListOf<String>()
            finishRecordingSave(
                requestSync = {},
                showSaved = { shown = true },
                clearDraft = { TraceRecordingDraftStore(tmp.root).clear() },
                log = { logs += it },
            )
            assertTrue(shown)
            assertEquals(listOf("event=draft_clear_failure reason=user_save error=DirectoryNotEmptyException"), logs)
            assertEquals(listOf("current.json"), tmp.root.list()!!.toList())
        }

    /** No test can build the view model, so its source is read: an unguarded throw would end the app at each start. */
    @Test
    fun everyClearInTheViewModelIsGuarded() {
        val clears = File(VIEW_MODEL).readLines().filter { "draftStore.clear()" in it }
        assertTrue("no clear was found", clears.isNotEmpty())
        assertEquals(emptyList<String>(), clears.filterNot { "runCatching {" in it || "clearDraft = {" in it })
    }

    @Test
    fun draftAccuracyMappingRoundTripPreservesAllFields() {
        val restored =
            restoreRecordingAccuracyProvenance(
                rawAccuracyMeters = 125f,
                effectiveAccuracyMeters = 18f,
                accuracyInterpretation = RECORDING_ACCURACY_INTERPRETATION_SUSPECT_CONSTANT_WATCH_GPS,
            )

        assertEquals(18f, restored.effectiveAccuracyMeters ?: -1f, 0f)
        assertEquals(
            RECORDING_ACCURACY_INTERPRETATION_SUSPECT_CONSTANT_WATCH_GPS,
            restored.interpretation,
        )
    }

    @Test
    fun legacyDraftDefaultsMissingProvenanceToRawAccuracy() {
        val restored =
            restoreRecordingAccuracyProvenance(
                rawAccuracyMeters = 125f,
                effectiveAccuracyMeters = null,
                accuracyInterpretation = null,
            )

        assertEquals(125f, restored.effectiveAccuracyMeters ?: -1f, 0f)
        assertEquals(RECORDING_ACCURACY_INTERPRETATION_RAW, restored.interpretation)
    }
}

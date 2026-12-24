package codes.madera.crossfog.watch.presentation.features.recording

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class TraceRecordingDraftStoreTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val logs = mutableListOf<String>()

    private fun store() = TraceRecordingDraftStore(tmp.root) { logs += it }

    @Test
    fun aDraftThatIsNotThereIsClearedWithoutALine() =
        runTest {
            store().clear("user_discard")
            assertEquals(emptyList<String>(), logs)
        }

    @Test
    fun aClearedDraftIsGone() =
        runTest {
            tmp.newFile("current.json")
            store().clear("user_discard")
            assertEquals(emptyList<String>(), tmp.root.list()!!.toList())
            assertEquals(emptyList<String>(), logs)
        }

    @Test
    fun aDraftThatStaysIsLoggedAndTheSaveStillEnds() =
        runTest {
            // A folder that is not empty stands in for a file that cannot be deleted.
            File(tmp.root, "current.json/in-the-way").mkdirs()
            tmp.newFile("current.json.tmp")
            tmp.newFile("current.gpx")
            var shown = false
            finishRecordingSave(
                requestSync = {},
                showSaved = { shown = true },
                clearDraft = { store().clear("user_save") },
                log = { error("the store logs it") },
            )
            assertTrue(shown)
            assertEquals(listOf("event=draft_clear_failure reason=user_save error=DirectoryNotEmptyException"), logs)
            assertEquals(listOf("current.json"), tmp.root.list()!!.toList())
        }

    @Test
    fun aCancelledClearIsNotAFailure() =
        runTest {
            val clearing = launch(start = CoroutineStart.UNDISPATCHED) { store().clear("user_discard") }
            clearing.cancelAndJoin()
            assertEquals(emptyList<String>(), logs)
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

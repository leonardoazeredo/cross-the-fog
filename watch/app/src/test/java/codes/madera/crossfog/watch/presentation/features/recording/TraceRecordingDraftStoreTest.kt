package codes.madera.crossfog.watch.presentation.features.recording

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeFalse
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

private const val CUT = "{\"active\":true,\"points\":["

class TraceRecordingDraftStoreTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val logs = mutableListOf<String>()

    private val current get() = File(tmp.root, "current.json")

    // The directory sync is android.system.Os, which a unit test does not have.
    private fun store(
        readText: (File) -> String = { it.readText() },
        rename: (File, File) -> Boolean = File::renameTo,
    ) = TraceRecordingDraftStore(tmp.root, syncDir = {}, readText = readText, rename = rename) { logs += it }

    private fun walk(distance: Double) = TraceRecordingUiState(active = true, distanceMeters = distance)

    private suspend fun TraceRecordingDraftStore.keep(distance: Double) = save(walk(distance), lastUiAction = null)

    private fun files() = tmp.root.list()!!.sorted()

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
    fun aDraftThatStaysIsLogged() =
        runTest {
            // A folder that is not empty stands in for a file that cannot be deleted.
            File(tmp.root, "current.json/in-the-way").mkdirs()
            tmp.newFile("current.json.tmp")
            tmp.newFile("current.gpx")
            store().clear("user_save")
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
    fun aMoveThatFailsKeepsTheOldDraftAndTheNextSaveWorks() =
        runTest {
            store().keep(1.0)
            val old = current.readText()
            var atTheMove: String? = null
            val failing =
                store(rename = { _, _ ->
                    atTheMove = current.takeIf(File::exists)?.readText()
                    false
                })
            val stats = saveStep("event=draft_failure reason=point_batch", { logs += it }) { failing.keep(2.0) }
            assertNull(stats)
            // Still there when the move was tried: nothing had deleted it to make room.
            assertEquals(old, atTheMove)
            assertEquals(old, current.readText())
            assertEquals(listOf("event=draft_failure reason=point_batch error=IOException"), logs)

            store().keep(3.0)
            assertEquals(3.0, store().load()!!.distanceMeters, 0.0)
            assertEquals(listOf("current.json"), files())
        }

    /** Runs [block] while nothing in the drafts' folder can be looked up. */
    private suspend fun whileNotSearchable(block: suspend () -> Unit) {
        assumeFalse("root searches any folder", System.getProperty("user.name") == "root")
        check(tmp.root.setExecutable(false))
        try {
            block()
        } finally {
            tmp.root.setExecutable(true)
        }
    }

    @Test
    fun aDraftThatCannotBeLookedUpIsNotWrittenOver() =
        runTest {
            store().keep(1.0)
            val old = current.readText()
            val store = store()
            whileNotSearchable { assertNull(store.load()) }
            store.keep(2.0)
            assertEquals(old, File(tmp.root, "unread-1.json").readText())
        }

    @Test
    fun aLookThatFailedWithNoDraftThereDoesNotStopTheNextSave() =
        runTest {
            val store = store()
            whileNotSearchable { assertNull(store.load()) }
            store.keep(1.0)
            assertEquals(listOf("current.json"), files())
        }

    @Test
    fun aWriteThatFailsKeepsTheOldDraft() =
        runTest {
            val store = store()
            store.keep(1.0)
            val old = current.readText()
            // A folder under the temporary name stands in for a full disk.
            File(tmp.root, "current.json.tmp").mkdir()
            assertTrue(runCatching { store.keep(2.0) }.isFailure)
            assertEquals(old, current.readText())
        }

    @Test
    fun aDraftThatIsReadOnTheSecondTryStaysWhereItIs() =
        runTest {
            store().keep(1.0)
            var reads = 0
            val draft = store(readText = { if (reads++ == 0) throw IOException(it.path) else it.readText() }).load()
            assertEquals(1.0, draft!!.distanceMeters, 0.0)
            assertEquals(listOf("current.json"), files())
            assertEquals(listOf("event=draft_read_failure error=IOException"), logs)
        }

    @Test
    fun aCutDraftIsSetAsideAndNeverWrittenOver() =
        runTest {
            current.writeText(CUT)
            val store = store()
            assertNull(store.load())
            assertEquals(listOf("damaged-1.json"), files())
            assertEquals(
                listOf("event=draft_read_failure error=JSONException", "event=draft_set_aside error=JSONException"),
                logs,
            )
            store.keep(1.0)
            store.clear("user_save")
            assertNull(store.load())
            assertEquals(listOf("damaged-1.json"), files())

            current.writeText("{}")
            assertNull(store().load())
            assertEquals(listOf("damaged-1.json", "damaged-2.json"), files())
            assertEquals(CUT, File(tmp.root, "damaged-1.json").readText())
        }

    @Test
    fun aDraftWithAPositionThatCannotBeIsDamaged() =
        runTest {
            current.writeText("""{"points":[{"lat":1000,"lon":0,"timeMillis":1}]}""")
            assertNull(store().load())
            assertEquals(listOf("damaged-1.json"), files())
        }

    @Test
    fun aDraftThatCouldNotBeReadComesBackWhenThereIsNoOther() =
        runTest {
            store().keep(1.0)
            val failing = store(readText = { throw IOException(it.path) })
            assertNull(failing.load())
            assertEquals(listOf("unread-1.json"), files())

            // A walk recorded meanwhile is read first, and the set aside one waits for its end.
            failing.keep(2.0)
            val store = store()
            assertEquals(2.0, store.load()!!.distanceMeters, 0.0)
            store.clear("user_save")
            assertEquals(1.0, store.load()!!.distanceMeters, 0.0)
            assertEquals(listOf("current.json"), files())
        }

    @Test
    fun outOfMemoryIsNotDamage() =
        runTest {
            store().keep(1.0)
            assertNull(store(readText = { throw OutOfMemoryError() }).load())
            assertEquals(listOf("unread-1.json"), files())
            assertNull(store(readText = { throw OutOfMemoryError() }).load())
            assertEquals(listOf("unread-1.json"), files())
            assertEquals("event=draft_still_unread error=OutOfMemoryError", logs.last())
        }

    @Test
    fun aSetAsideDraftThatTurnsOutDamagedIsNotReadAgain() =
        runTest {
            File(tmp.root, "unread-1.json").writeText(CUT)
            assertNull(store().load())
            assertEquals(listOf("damaged-1.json"), files())
        }

    @Test
    fun aSetAsideDraftThatCannotTakeItsNameBackIsNotRestored() =
        runTest {
            store().keep(1.0)
            current.renameTo(File(tmp.root, "unread-1.json"))
            assertNull(store(rename = { _, _ -> false }).load())
            assertEquals(listOf("unread-1.json"), files())
            assertEquals(listOf("event=draft_take_back_failure"), logs)
        }

    @Test
    fun aDraftThatCannotBeSetAsideIsNeitherWrittenOverNorDeleted() =
        runTest {
            current.writeText(CUT)
            // Only the setting aside is refused: the save's own move would work, and must not be reached.
            val store = store(rename = { from, to -> from.name != "current.json" && from.renameTo(to) })
            assertNull(store.load())
            assertTrue(runCatching { store.keep(1.0) }.exceptionOrNull() is IOException)
            store.clear("user_discard")
            assertEquals(CUT, current.readText())
            assertTrue("event=draft_set_aside_failure error=JSONException" in logs)
        }

    @Test
    fun aTemporaryFileLeftByAKillIsNotADraft() =
        runTest {
            store().keep(1.0)
            current.renameTo(File(tmp.root, "current.json.tmp"))
            assertNull(store().load())
            assertFalse(current.exists())
        }

    @Test
    fun aSaveWaitsForTheLoadThatIsStillReading() =
        runBlocking {
            current.writeText(CUT)
            val read = CountDownLatch(1)
            val store =
                store(readText = {
                    read.await(10, TimeUnit.SECONDS)
                    it.readText()
                })
            val loading = async(start = CoroutineStart.UNDISPATCHED) { store.load() }
            val saving = async(start = CoroutineStart.UNDISPATCHED) { store.keep(1.0) }
            delay(200)
            assertEquals(CUT, current.readText())
            read.countDown()
            loading.await()
            saving.await()
            assertEquals(CUT, File(tmp.root, "damaged-1.json").readText())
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

package codes.madera.crossfog.watch.presentation.features.gpx

import codes.madera.crossfog.link.ItemKind
import codes.madera.crossfog.link.ItemLedger
import codes.madera.crossfog.watch.R
import codes.madera.crossfog.watch.data.repository.GpxFiles
import codes.madera.crossfog.watch.link.MemoryLedger
import codes.madera.crossfog.watch.link.UnqueuedWalk
import codes.madera.crossfog.watch.link.UnqueuedWalks
import codes.madera.crossfog.watch.link.WatchOutbox
import codes.madera.crossfog.watch.link.sha256Hex
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

private const val DIR = "/gpx"
private const val WALK_ID = "0f8fad5b-d9cb-469f-a165-70867728950e"
private val EXISTS = "text ${R.string.gpx_a_gpx_with_that_name_already_exists}"

/** Files by their exact name, oldest first: "walk.gpx" and "Walk.gpx" are two, whatever disk the test runs on. */
private class ExactNames(
    vararg names: String,
) : GpxFiles {
    val files = linkedMapOf(*names.map { it to "old $it" }.toTypedArray())
    var active = emptySet<String>()
    var writeFails = false

    override suspend fun listGpxFiles() = files.keys.map { File(DIR, it) }

    override suspend fun saveGpx(
        fileName: String,
        gpx: ByteArray,
    ) {
        check(!writeFails) { "no room" }
        files[fileName] = String(gpx)
    }

    override suspend fun fileExists(fileName: String) = fileName in files

    override suspend fun deleteGpxFile(path: String) {
        active = active - path
        files.remove(File(path).name)
    }

    override fun getActiveGpxFiles() = flowOf(active)

    override suspend fun setActiveGpxFiles(paths: Set<String>) {
        active = paths
    }
}

class GpxRenameStepTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private fun walks(on: ExactNames) = UnqueuedWalks({ tmp.root }, {}, { on.files[it]?.toByteArray() }) {}

    private suspend fun ExactNames.rename(
        from: String,
        to: String,
        walks: UnqueuedWalks = walks(this),
    ): Result<File> =
        runCatching {
            replaceRenamedGpx(File(DIR, from), to, "new title".toByteArray(), this, walks) { "text $it" }
        }

    @Test
    fun aRenameThatChangesOnlyTheCaseLeavesOneFileStillOnTheMap() =
        runTest {
            val repository = ExactNames("walk.gpx", "other.gpx")
            repository.active = setOf("$DIR/walk.gpx", "$DIR/other.gpx")
            assertEquals(File(DIR, "Walk.gpx"), repository.rename("walk.gpx", "Walk.gpx").getOrThrow())
            assertEquals(mapOf("other.gpx" to "old other.gpx", "Walk.gpx" to "new title"), repository.files)
            assertEquals(setOf("$DIR/Walk.gpx", "$DIR/other.gpx"), repository.active)
        }

    @Test
    fun aFileNotOnTheMapStaysOffIt() =
        runTest {
            val repository = ExactNames("walk.gpx")
            repository.rename("walk.gpx", "Walk.gpx").getOrThrow()
            assertEquals(emptySet<String>(), repository.active)
        }

    @Test
    fun aNameThatAnotherFileHasIsRefusedAlsoWhenOnlyTheCaseDiffers() =
        runTest {
            listOf("Walk.gpx", "other.gpx").forEach { taken ->
                val repository = ExactNames("walk.gpx", taken)
                assertEquals(EXISTS, repository.rename("walk.gpx", taken).exceptionOrNull()?.message)
                assertEquals(mapOf("walk.gpx" to "old walk.gpx", taken to "old $taken"), repository.files)
            }
        }

    @Test
    fun aThirdFileWhoseNameDiffersInCaseIsNotTakenForTheSavedOne() =
        runTest {
            val repository = ExactNames("trip.gpx", "walk.gpx")
            repository.active = setOf("$DIR/walk.gpx")
            assertEquals(File(DIR, "Trip.gpx"), repository.rename("walk.gpx", "Trip.gpx").getOrThrow())
            assertEquals(mapOf("trip.gpx" to "old trip.gpx", "Trip.gpx" to "new title"), repository.files)
            assertEquals(setOf("$DIR/Trip.gpx"), repository.active)
        }

    @Test
    fun aNewTitleWithTheSameFileNameKeepsTheFile() =
        runTest {
            val repository = ExactNames("walk.gpx")
            repository.active = setOf("$DIR/walk.gpx")
            assertEquals(File(DIR, "walk.gpx"), repository.rename("walk.gpx", "walk.gpx").getOrThrow())
            assertEquals(mapOf("walk.gpx" to "new title"), repository.files)
            assertEquals(setOf("$DIR/walk.gpx"), repository.active)
        }

    @Test
    fun aWriteThatFailsLeavesTheOldFile() =
        runTest {
            val repository = ExactNames("walk.gpx")
            repository.writeFails = true
            assertEquals("no room", repository.rename("walk.gpx", "Walk.gpx").exceptionOrNull()?.message)
            assertEquals(mapOf("walk.gpx" to "old walk.gpx"), repository.files)
        }

    @Test
    fun aWaitingWalkFollowsARenameThatChangesOnlyTheCase() =
        runTest {
            val repository = ExactNames("walk.gpx")
            val walks = walks(repository)
            walks.put(UnqueuedWalk("walk.gpx", sha256Hex("old walk.gpx".toByteArray()), WALK_ID, "1.4.2"))
            repository.rename("walk.gpx", "Walk.gpx", walks).getOrThrow()
            val outbox = WatchOutbox(File(tmp.root, "outbox"), ItemLedger(MemoryLedger(), ItemKind.ACTIVITY), {})
            walks.retry { outbox }
            val offer = outbox.next()!!
            assertEquals(listOf(WALK_ID, "new title"), listOf(offer.activityId, offer.gpx))
            assertEquals(1, outbox.queuedCount())
        }
}

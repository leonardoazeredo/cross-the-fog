package codes.madera.crossfog.watch.presentation.features.recording

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

private const val PATH = "/gpx/My secret walk.gpx"

private class Boom : RuntimeException("cannot open $PATH")

class RecordingSaveStepsTest {
    private val done = mutableListOf<String>()
    private val logs = mutableListOf<String>()

    /** Checked after each test: a step swallows what is thrown in it, a failed assertion too. */
    private val wrongValues = mutableListOf<String>()

    @After
    fun eachStepWasGivenTheRightValue() = assertEquals(emptyList<String>(), wrongValues)

    private fun check(
        step: String,
        expected: String,
        given: String?,
    ) {
        if (given != expected) wrongValues += "$step: $given"
    }

    private suspend fun save(
        write: () -> String? = { "sha" },
        queue: () -> Boolean = { true },
        afterQueue: () -> Unit = {},
        findPath: () -> String = { PATH },
        readBack: () -> String = { "points=2" },
        showOnMap: suspend () -> Unit = {},
    ): Boolean =
        writeRecordingThenFollow(
            write = { write().also { done += "write" } },
            queue = { sha256 ->
                check("queue", "sha", sha256)
                done += "queue"
                queue()
            },
            afterQueue = {
                done += "timing"
                afterQueue()
            },
            findPath = { findPath().also { done += "path" } },
            readBack = { path ->
                check("readBack", PATH, path)
                readBack().also { done += "check" }
            },
            showOnMap = { path ->
                check("showOnMap", PATH, path)
                showOnMap()
                done += "map"
            },
            log = { logs += it },
        )

    private suspend fun finish(
        requestSync: () -> Unit = {},
        clearDraft: suspend () -> Unit = {},
    ) = finishRecordingSave(
        requestSync = {
            done += "sync"
            requestSync()
        },
        showSaved = { done += "shown" },
        clearDraft = {
            clearDraft()
            done += "cleared"
        },
        log = { logs += it },
    )

    @Test
    fun theStepsRunInOrder() =
        runTest {
            assertTrue(save())
            finish()
            assertEquals(listOf("write", "queue", "timing", "path", "check", "map", "sync", "shown", "cleared"), done)
            assertEquals(listOf("event=saved_gpx_verified points=2"), logs)
        }

    @Test
    fun aThrowFromTheQueueStepLeavesTheWalkSavedAndNotQueued() =
        runTest {
            assertFalse(save(queue = { throw Boom() }))
            assertEquals(listOf("write", "queue", "timing", "path", "check", "map"), done)
        }

    @Test
    fun aQueueStepThatAnswersNoLeavesTheWalkSavedAndNotQueued() =
        runTest {
            assertFalse(save(queue = { false }))
            assertEquals(listOf("write", "queue", "timing", "path", "check", "map"), done)
            assertEquals(listOf("event=saved_gpx_verified points=2"), logs)
        }

    @Test
    fun aThrowFromTheTimingStepLeavesTheWalkSavedAndQueued() =
        runTest {
            assertTrue(save(afterQueue = { throw Boom() }))
            assertEquals(listOf("write", "queue", "timing", "path", "check", "map"), done)
            assertEquals(listOf("event=save_timing_failure error=Boom", "event=saved_gpx_verified points=2"), logs)
        }

    @Test
    fun aThrowFromThePathStepLeavesTheWalkQueuedAndNotShown() =
        runTest {
            assertTrue(save(findPath = { throw Boom() }))
            assertEquals(listOf("write", "queue", "timing"), done)
        }

    @Test
    fun aThrowFromTheMapStepLeavesTheWalkSavedAndQueuedOnce() =
        runTest {
            assertTrue(save(showOnMap = { throw Boom() }))
            assertEquals(1, done.count { it == "queue" })
        }

    @Test
    fun aThrowFromTheSyncRequestStillClearsTheDraft() =
        runTest {
            finish(requestSync = { throw Boom() })
            assertEquals(listOf("sync", "shown", "cleared"), done)
        }

    @Test
    fun aThrowFromTheWriteIsAFailedSaveAndNothingIsQueued() =
        runTest {
            val failure = runCatching { save(write = { throw IOException("disk full") }) }.exceptionOrNull()
            assertTrue(failure is IOException)
            assertTrue(done.isEmpty())
        }

    @Test
    fun aFailureIsLoggedByItsClassWithoutTheFileName() =
        runTest {
            save(queue = { throw Boom() }, readBack = { throw Boom() }, showOnMap = { throw Boom() })
            save(findPath = { throw Boom() })
            finish(requestSync = { throw Boom() }, clearDraft = { throw Boom() })
            assertEquals(
                listOf(
                    "event=save_queue_failure error=Boom",
                    "event=saved_gpx_verify_failed error=Boom",
                    "event=save_map_failure error=Boom",
                    "event=save_path_failure error=Boom",
                    "event=save_sync_failure error=Boom",
                    "event=draft_clear_failure reason=user_save error=Boom",
                ),
                logs,
            )
        }

    @Test
    fun aCancelledSaveStopsAtTheStepItWasIn() =
        runTest {
            var returned = false
            val job =
                launch {
                    val self = coroutineContext[Job]!!
                    save(
                        showOnMap = {
                            self.cancel()
                            throw CancellationException()
                        },
                    )
                    returned = true
                }
            job.join()
            assertFalse(returned)
            assertTrue(logs.none { "failure" in it })
        }

    @Test
    fun aCancellationThatIsNotTheSavesOwnIsAFailedStep() =
        runTest {
            assertTrue(save(showOnMap = { throw CancellationException() }))
            assertEquals("event=save_map_failure error=CancellationException", logs.last())
        }
}

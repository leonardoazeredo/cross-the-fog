package codes.madera.crossfog.watch.presentation.features.recording

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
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
        write: suspend () -> String? = { "sha" },
        queue: () -> Boolean = { true },
        afterQueue: () -> Unit = {},
        findPath: () -> String = { PATH },
        readBack: () -> String = { "points=2" },
        showOnMap: suspend () -> Unit = {},
        clearDraft: () -> Unit = {},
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
            findPath = {
                // Suspends like the real one, so a cancelled save stops here.
                yield()
                findPath().also { done += "path" }
            },
            clearDraft = {
                // Suspends like the real one, which a cancelled save would otherwise never get through.
                yield()
                clearDraft()
                done += "cleared"
            },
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

    private suspend fun finish(requestSync: () -> Unit = {}) =
        finishRecordingSave(
            requestSync = {
                done += "sync"
                requestSync()
            },
            showSaved = { done += "shown" },
            log = { logs += it },
        )

    @Test
    fun theStepsRunInOrder() =
        runTest {
            assertTrue(save())
            finish()
            assertEquals(listOf("write", "queue", "timing", "cleared", "path", "check", "map", "sync", "shown"), done)
            assertEquals(listOf("event=saved_gpx_verified points=2"), logs)
        }

    @Test
    fun aThrowFromTheQueueStepLeavesTheWalkSavedAndNotQueued() =
        runTest {
            assertFalse(save(queue = { throw Boom() }))
            assertEquals(listOf("write", "queue", "timing", "cleared", "path", "check", "map"), done)
        }

    @Test
    fun aQueueStepThatAnswersNoLeavesTheWalkSavedAndNotQueued() =
        runTest {
            assertFalse(save(queue = { false }))
            assertEquals(listOf("write", "queue", "timing", "cleared", "path", "check", "map"), done)
            assertEquals(listOf("event=saved_gpx_verified points=2"), logs)
        }

    @Test
    fun aThrowFromTheDraftClearLeavesTheWalkSavedAndQueued() =
        runTest {
            assertTrue(save(clearDraft = { throw Boom() }))
            assertEquals(listOf("write", "queue", "timing", "path", "check", "map"), done)
            assertEquals(listOf("event=draft_clear_failure error=Boom", "event=saved_gpx_verified points=2"), logs)
        }

    @Test
    fun aThrowFromTheTimingStepLeavesTheWalkSavedAndQueued() =
        runTest {
            assertTrue(save(afterQueue = { throw Boom() }))
            assertEquals(listOf("write", "queue", "timing", "cleared", "path", "check", "map"), done)
            assertEquals(listOf("event=save_timing_failure error=Boom", "event=saved_gpx_verified points=2"), logs)
        }

    @Test
    fun aThrowFromThePathStepLeavesTheWalkQueuedAndNotShown() =
        runTest {
            assertTrue(save(findPath = { throw Boom() }))
            assertEquals(listOf("write", "queue", "timing", "cleared"), done)
        }

    @Test
    fun aThrowFromTheMapStepLeavesTheWalkSavedAndQueuedOnce() =
        runTest {
            assertTrue(save(showOnMap = { throw Boom() }))
            assertEquals(1, done.count { it == "queue" })
        }

    @Test
    fun aThrowFromTheSyncRequestStillShowsTheWalkAsSaved() =
        runTest {
            finish(requestSync = { throw Boom() })
            assertEquals(listOf("sync", "shown"), done)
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
            finish(requestSync = { throw Boom() })
            assertEquals(
                listOf(
                    "event=save_queue_failure error=Boom",
                    "event=saved_gpx_verify_failed error=Boom",
                    "event=save_map_failure error=Boom",
                    "event=save_path_failure error=Boom",
                    "event=save_sync_failure error=Boom",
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

    /** Runs [step] in a job that it can cancel, and waits for its end. */
    private suspend fun kotlinx.coroutines.CoroutineScope.cancellable(step: suspend (cancel: () -> Unit) -> Unit) =
        launch {
            val self = coroutineContext[Job]!!
            step { self.cancel() }
        }.join()

    @Test
    fun aCancelDuringTheWriteStillQueuesTheWalkAndClearsTheDraft() =
        runTest {
            cancellable { cancel ->
                save(
                    write = {
                        cancel()
                        yield()
                        "sha"
                    },
                )
            }
            assertEquals(listOf("write", "queue", "timing", "cleared"), done)
            assertEquals(emptyList<String>(), logs)
        }

    @Test
    fun aCancelBeforeTheWriteLeavesTheDraft() =
        runTest {
            cancellable { cancel ->
                cancel()
                save()
            }
            assertEquals(emptyList<String>(), done)
        }

    @Test
    fun aCancelledStepIsNotLoggedAsAFailure() =
        runTest {
            cancellable { cancel ->
                saveStep("event=draft_failure", { logs += it }) {
                    cancel()
                    yield()
                }
            }
            assertEquals(emptyList<String>(), logs)
        }

    @Test
    fun noLineOfTheViewModelTakesATitleAFileNameOrAPosition() {
        val source =
            File(
                "src/main/java/codes/madera/crossfog/watch/presentation/features/recording/TraceRecordingViewModel.kt",
            ).readText()
        // What a string template takes in, braces or not.
        val taken = Regex("""\$\{[^}]*|\$\w+""").findAll(source).map { it.value }.toList()
        assertTrue("too few templates were found: ${taken.size}", taken.size > 100)
        // An error, and what a failed result holds, go in by class only.
        val private =
            Regex(
                """(?i)title|fileName|path\b|latitude|longitude|latLong|tileId|message|""" +
                    """(\berror\b|exceptionOrNull\(\))(?!\??\.javaClass)""",
            )
        assertEquals(emptyList<String>(), taken.filter { private.containsMatchIn(it) })
        // Its one draft line goes through saveStep, which says nothing of a cancellation.
        assertTrue("saveStep(\"event=draft_failure" in source)
    }

    @Test
    fun aCancellationThatIsNotTheSavesOwnIsAFailedStep() =
        runTest {
            assertTrue(save(showOnMap = { throw CancellationException() }))
            assertEquals("event=save_map_failure error=CancellationException", logs.last())
        }
}

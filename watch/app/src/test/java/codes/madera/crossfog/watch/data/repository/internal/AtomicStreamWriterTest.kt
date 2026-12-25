package codes.madera.crossfog.watch.data.repository.internal

import codes.madera.crossfog.watch.core.service.diagnostics.DebugTelemetry
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.SyncFailedException
import java.nio.file.FileSystemException
import java.nio.file.Files
import java.security.MessageDigest

class AtomicStreamWriterTest {
    private val logs = mutableListOf<String>()

    @Before
    fun startWithNoCapture() {
        DebugTelemetry.setTransitionMarkersEnabledForTests(false)
        DebugTelemetry.setEnabledFromCaptureSettings(false)
        DebugTelemetry.clear()
    }

    @After
    fun stopCapture() {
        DebugTelemetry.setEnabledFromCaptureSettings(false)
        DebugTelemetry.clear()
        DebugTelemetry.setTransitionMarkersEnabledForTests(true)
    }

    @Test
    fun freshWriteComputesSha256() =
        runTest {
            val dir = createTempDir()
            val payload = "fresh-payload".toByteArray()

            val result =
                AtomicStreamWriter.writeAtomic(
                    dir = dir,
                    fileName = "sample.map",
                    inputStream = payload.inputStream(),
                    onProgress = {},
                    options =
                        AtomicStreamWriter.Options(
                            fsync = false,
                            computeSha256 = true,
                        ),
                )

            assertEquals(payload.size.toLong(), result.bytesCopied)
            assertEquals(sha256(payload), result.sha256)
            assertArrayEquals(payload, File(dir, "sample.map").readBytes())
            assertFalse(File(dir, ".sample.map.part").exists())
        }

    @Test
    fun resumedWritePromotesFileAndDefersSha256ToFinalVerification() =
        runTest {
            val dir = createTempDir()
            val existing = "already-downloaded-".toByteArray()
            val appended = "new-bytes".toByteArray()
            val partFile = File(dir, ".sample.map.part")
            partFile.writeBytes(existing)

            val result =
                AtomicStreamWriter.writeAtomic(
                    dir = dir,
                    fileName = "sample.map",
                    inputStream = appended.inputStream(),
                    onProgress = {},
                    options =
                        AtomicStreamWriter.Options(
                            fsync = false,
                            resumeOffset = existing.size.toLong(),
                            computeSha256 = true,
                        ),
                )

            val combined = existing + appended
            assertEquals(combined.size.toLong(), result.bytesCopied)
            assertNull(result.sha256)
            assertArrayEquals(combined, File(dir, "sample.map").readBytes())
            assertFalse(partFile.exists())
        }

    @Test
    fun resumedWriteTruncatesPartialBackToRequestedOffsetBeforeAppend() =
        runTest {
            val dir = createTempDir()
            val existing = "already-downloaded-extra".toByteArray()
            val appended = "new-bytes".toByteArray()
            val partFile = File(dir, ".sample.map.part")
            partFile.writeBytes(existing)

            val result =
                AtomicStreamWriter.writeAtomic(
                    dir = dir,
                    fileName = "sample.map",
                    inputStream = appended.inputStream(),
                    onProgress = {},
                    options =
                        AtomicStreamWriter.Options(
                            fsync = false,
                            resumeOffset = "already-downloaded-".toByteArray().size.toLong(),
                            computeSha256 = true,
                        ),
                )

            val combined = "already-downloaded-".toByteArray() + appended
            assertEquals(combined.size.toLong(), result.bytesCopied)
            assertNull(result.sha256)
            assertArrayEquals(combined, File(dir, "sample.map").readBytes())
            assertFalse(partFile.exists())
        }

    @Test
    fun restartFromZeroDropsStalePartialAndComputesSha256() =
        runTest {
            val dir = createTempDir()
            File(dir, ".sample.map.part").writeBytes("stale".toByteArray())
            val payload = "replacement".toByteArray()

            val result =
                AtomicStreamWriter.writeAtomic(
                    dir = dir,
                    fileName = "sample.map",
                    inputStream = payload.inputStream(),
                    onProgress = {},
                    options =
                        AtomicStreamWriter.Options(
                            fsync = false,
                            resumeOffset = 0L,
                            computeSha256 = true,
                        ),
                )

            assertEquals(payload.size.toLong(), result.bytesCopied)
            assertEquals(sha256(payload), result.sha256)
            assertArrayEquals(payload, File(dir, "sample.map").readBytes())
            assertFalse(File(dir, ".sample.map.part").exists())
        }

    @Test
    fun incompleteRequiredWriteNeverPromotesAndCleansUpPartial() =
        runTest {
            val dir = createTempDir()
            val error =
                runCatching {
                    AtomicStreamWriter.writeAtomic(
                        dir = dir,
                        fileName = "sample.map",
                        inputStream = ByteArrayInputStream("short".toByteArray()),
                        onProgress = {},
                        options =
                            AtomicStreamWriter.Options(
                                fsync = false,
                                expectedSize = 10L,
                                requireExactSize = true,
                                keepPartialOnFailure = false,
                            ),
                    )
                }.exceptionOrNull()

            assertTrue(error is IOException)
            assertFalse(File(dir, "sample.map").exists())
            assertFalse(File(dir, ".sample.map.part").exists())
        }

    @Test
    fun checksumMismatchPreservesExistingDestinationAndCleansPartial() =
        runTest {
            val dir = createTempDir()
            val existing = "known-good-map".toByteArray()
            val payload = "invalid-replacement".toByteArray()
            val finalFile = File(dir, "sample.map").apply { writeBytes(existing) }
            val partFile = File(dir, ".sample.map.part")
            val error =
                runCatching {
                    AtomicStreamWriter.writeAtomic(
                        dir = dir,
                        fileName = finalFile.name,
                        inputStream = payload.inputStream(),
                        onProgress = {},
                        options =
                            AtomicStreamWriter.Options(
                                fsync = false,
                                expectedSize = payload.size.toLong(),
                                requireExactSize = true,
                                expectedSha256 = sha256("different-data".toByteArray()),
                                computeSha256 = true,
                            ),
                    )
                }.exceptionOrNull()

            assertTrue(error is IOException)
            assertEquals("checksum_mismatch", error?.message)
            assertArrayEquals(existing, finalFile.readBytes())
            assertFalse(partFile.exists())
        }

    @Test
    fun emptyOrTruncatedReplacementPreservesExistingDestinationAndCleansPartial() =
        runTest {
            val dir = createTempDir()
            val existing = "known-good-map".toByteArray()
            val finalFile = File(dir, "sample.map").apply { writeBytes(existing) }
            val partFile = File(dir, ".sample.map.part")
            val error =
                runCatching {
                    AtomicStreamWriter.writeAtomic(
                        dir = dir,
                        fileName = finalFile.name,
                        inputStream = ByteArrayInputStream(byteArrayOf()),
                        onProgress = {},
                        options =
                            AtomicStreamWriter.Options(
                                fsync = false,
                                expectedSize = 4_567_781L,
                                requireExactSize = true,
                            ),
                    )
                }.exceptionOrNull()

            assertTrue(error is IOException)
            assertEquals("INCOMPLETE_FILE: expected=4567781 got=0", error?.message)
            assertArrayEquals(existing, finalFile.readBytes())
            assertFalse(partFile.exists())
        }

    @Test
    fun oversizedReplacementPreservesExistingDestinationAndCleansPartial() =
        runTest {
            val dir = createTempDir()
            val existing = "known-good-map".toByteArray()
            val finalFile = File(dir, "sample.map").apply { writeBytes(existing) }
            val partFile = File(dir, ".sample.map.part")
            val error =
                runCatching {
                    AtomicStreamWriter.writeAtomic(
                        dir = dir,
                        fileName = finalFile.name,
                        inputStream = ByteArrayInputStream("too-long".toByteArray()),
                        onProgress = {},
                        options =
                            AtomicStreamWriter.Options(
                                fsync = false,
                                expectedSize = 4L,
                                requireExactSize = true,
                            ),
                    )
                }.exceptionOrNull()

            assertTrue(error is IOException)
            assertEquals("TOO_MUCH_DATA: expected=4 got>8", error?.message)
            assertArrayEquals(existing, finalFile.readBytes())
            assertFalse(partFile.exists())
        }

    @Test
    fun exactSizeAndMatchingChecksumPromoteStagedFile() =
        runTest {
            val dir = createTempDir()
            val payload = "complete-map".toByteArray()

            val result =
                AtomicStreamWriter.writeAtomic(
                    dir = dir,
                    fileName = "sample.map",
                    inputStream = payload.inputStream(),
                    onProgress = {},
                    options =
                        AtomicStreamWriter.Options(
                            fsync = false,
                            expectedSize = payload.size.toLong(),
                            requireExactSize = true,
                            expectedSha256 = sha256(payload),
                            computeSha256 = true,
                        ),
                )

            assertEquals(payload.size.toLong(), result.bytesCopied)
            assertEquals(sha256(payload), result.sha256)
            assertArrayEquals(payload, File(dir, "sample.map").readBytes())
        }

    @Test
    fun checksumComputationFailureDoesNotPromote() =
        runTest {
            val dir = createTempDir()
            val existing = "known-good-map".toByteArray()
            val finalFile = File(dir, "sample.map").apply { writeBytes(existing) }
            val payload = "replacement".toByteArray()
            val error =
                runCatching {
                    AtomicStreamWriter.writeAtomic(
                        dir = dir,
                        fileName = finalFile.name,
                        inputStream = payload.inputStream(),
                        onProgress = {},
                        options =
                            AtomicStreamWriter.Options(
                                fsync = false,
                                expectedSize = payload.size.toLong(),
                                requireExactSize = true,
                                expectedSha256 = sha256(payload),
                                computeSha256 = false,
                            ),
                    )
                }.exceptionOrNull()

            assertTrue(error is IOException)
            assertArrayEquals(existing, finalFile.readBytes())
            assertFalse(File(dir, ".sample.map.part").exists())
        }

    @Test
    fun zeroExpectedSizeAcceptsLegitimateEmptyFile() =
        runTest {
            val dir = createTempDir()

            val result =
                AtomicStreamWriter.writeAtomic(
                    dir = dir,
                    fileName = "empty.gpx",
                    inputStream = ByteArrayInputStream(byteArrayOf()),
                    onProgress = {},
                    options =
                        AtomicStreamWriter.Options(
                            fsync = false,
                            expectedSize = 0L,
                            requireExactSize = true,
                            expectedSha256 = sha256(byteArrayOf()),
                            computeSha256 = true,
                        ),
                )

            assertEquals(0L, result.bytesCopied)
            assertArrayEquals(byteArrayOf(), File(dir, "empty.gpx").readBytes())
        }

    @Test
    fun retryAfterValidationFailureCanPromoteValidFile() =
        runTest {
            val dir = createTempDir()
            val invalid = "short".toByteArray()
            val valid = "valid-retry".toByteArray()
            val firstError =
                runCatching {
                    AtomicStreamWriter.writeAtomic(
                        dir = dir,
                        fileName = "retry.map",
                        inputStream = invalid.inputStream(),
                        onProgress = {},
                        options =
                            AtomicStreamWriter.Options(
                                fsync = false,
                                expectedSize = 10L,
                                requireExactSize = true,
                            ),
                    )
                }.exceptionOrNull()
            assertTrue(firstError is IOException)
            assertFalse(File(dir, ".retry.map.part").exists())

            AtomicStreamWriter.writeAtomic(
                dir = dir,
                fileName = "retry.map",
                inputStream = valid.inputStream(),
                onProgress = {},
                options =
                    AtomicStreamWriter.Options(
                        fsync = false,
                        expectedSize = valid.size.toLong(),
                        requireExactSize = true,
                        expectedSha256 = sha256(valid),
                        computeSha256 = true,
                    ),
            )

            assertArrayEquals(valid, File(dir, "retry.map").readBytes())
        }

    @Test
    fun aMoveThatFailsLeavesNothingUnderAFreeName() =
        runTest {
            val dir = createTempDir()
            val error = writeWithFailingMove(dir, keepPartialOnFailure = false)

            assertEquals("Rename and Copy failed for sample.map", error?.message)
            assertEquals(listOf("event=move_failure error=FileSystemException"), logs)
            assertEquals(emptyList<String>(), dir.list()!!.toList())
        }

    @Test
    fun aMoveThatFailsLeavesTheOlderFileWhole() =
        runTest {
            val dir = createTempDir()
            val finalFile = File(dir, "sample.map").apply { writeText("known-good-map") }
            val error = writeWithFailingMove(dir, keepPartialOnFailure = false)

            assertTrue(error is IOException)
            assertEquals("known-good-map", finalFile.readText())
            assertFalse(File(dir, ".sample.map.part").exists())
        }

    @Test
    fun aRealMoveThatFailsIsAFailedWrite() =
        runTest {
            val dir = createTempDir()
            // Only an atomic move refuses an empty folder; any other would delete it to make room.
            val inTheWay = File(dir, "sample.map").apply { mkdir() }
            val error =
                runCatching {
                    AtomicStreamWriter.writeAtomic(dir, "sample.map", "payload".byteInputStream(), onProgress = {})
                }.exceptionOrNull()

            assertTrue(error is IOException)
            assertTrue(inTheWay.isDirectory)
            assertEquals(listOf("sample.map"), dir.list()!!.toList())
        }

    @Test
    fun aMoveThatFailsKeepsThePartialWhenAsked() =
        runTest {
            val dir = createTempDir()
            val finalFile = File(dir, "sample.map").apply { writeText("known-good-map") }
            writeWithFailingMove(dir, keepPartialOnFailure = true)

            assertEquals("known-good-map", finalFile.readText())
            assertEquals("replacement", File(dir, ".sample.map.part").readText())
        }

    @Test
    fun aResumedWriteWhoseMoveFailsFollowsTheSameRules() =
        runTest {
            listOf(true, false).forEach { keep ->
                val dir = createTempDir()
                val finalFile = File(dir, "sample.map").apply { writeText("known-good-map") }
                val partFile = File(dir, ".sample.map.part").apply { writeText("first-half-") }
                val error = writeWithFailingMove(dir, keepPartialOnFailure = keep, resumeOffset = partFile.length())

                assertTrue(error is IOException)
                assertEquals("known-good-map", finalFile.readText())
                assertEquals(if (keep) "first-half-replacement" else null, partFile.takeIf { it.exists() }?.readText())
            }
        }

    @Test
    fun aWriteReplacesAnOlderFile() =
        runTest {
            val dir = createTempDir()
            File(dir, "sample.map").writeText("known-good-map")
            AtomicStreamWriter.writeAtomic(dir, "sample.map", "replacement".byteInputStream(), onProgress = {})

            assertEquals("replacement", File(dir, "sample.map").readText())
            assertEquals(listOf("sample.map"), dir.list()!!.toList())
        }

    @Test
    fun aSyncThatFailsIsLoggedByItsClassAndTheWriteGoesOn() =
        runTest {
            val dir = createTempDir()
            val disk =
                AtomicStreamWriter.DiskSteps(
                    sync = { throw SyncFailedException("sample.map") },
                    log = { logs += it },
                )
            AtomicStreamWriter.writeAtomic(
                dir = dir,
                fileName = "sample.map",
                inputStream = "payload".byteInputStream(),
                onProgress = {},
                options = AtomicStreamWriter.Options(disk = disk),
            )

            assertEquals("payload", File(dir, "sample.map").readText())
            assertEquals(listOf("event=sync_failure error=SyncFailedException"), logs)
        }

    @Test
    fun theLineOfAFinishedWriteDoesNotNameTheFile() =
        runTest {
            DebugTelemetry.setEnabledFromCaptureSettings(true)
            // android.util.Log throws here, after the line is kept.
            runCatching {
                AtomicStreamWriter.writeAtomic(
                    dir = createTempDir(),
                    fileName = NAMED,
                    inputStream = "payload".byteInputStream(),
                    onProgress = {},
                    options = AtomicStreamWriter.Options(fsync = false, diagnosticContext = "route=$NAMED"),
                )
            }

            val line = DebugTelemetry.snapshot().single().substringAfter("[AtomicStreamWriter] ")
            val shape =
                Regex(
                    """event=atomic_output_complete written=7B durationMs=\d+ outputThroughputMiBps=\d+\.\d\d """ +
                        """inputReadMs=\d+ outputWriteMs=\d+ flushMs=\d+ fsyncMs=0 commitDurationMs=\d+ fsync=false""",
                )
            assertTrue(line, shape.matches(line))
        }

    @Test
    fun theLineOfACutPartialDoesNotNameTheFile() =
        runTest {
            val dir = createTempDir()
            File(dir, ".$NAMED.part").writeText("first-half-and-more")
            AtomicStreamWriter.writeAtomic(
                dir = dir,
                fileName = NAMED,
                inputStream = "second-half".byteInputStream(),
                onProgress = {},
                options =
                    AtomicStreamWriter.Options(
                        fsync = false,
                        resumeOffset = 11L,
                        disk = AtomicStreamWriter.DiskSteps(log = { logs += it }),
                    ),
            )

            assertEquals(listOf("event=partial_truncate from=19 to=11"), logs)
        }

    private suspend fun writeWithFailingMove(
        dir: File,
        keepPartialOnFailure: Boolean,
        resumeOffset: Long = 0L,
    ): Throwable? =
        runCatching {
            AtomicStreamWriter.writeAtomic(
                dir = dir,
                fileName = "sample.map",
                inputStream = "replacement".byteInputStream(),
                onProgress = {},
                options =
                    AtomicStreamWriter.Options(
                        fsync = false,
                        resumeOffset = resumeOffset,
                        keepPartialOnFailure = keepPartialOnFailure,
                        disk =
                            AtomicStreamWriter.DiskSteps(
                                move = { from, _ -> throw FileSystemException(from.path) },
                                log = { logs += it },
                            ),
                    ),
            )
        }.exceptionOrNull()

    private fun createTempDir(): File =
        Files.createTempDirectory("atomic-stream-writer-test").toFile().apply {
            deleteOnExit()
        }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest
            .getInstance("SHA-256")
            .digest(bytes)
            .joinToString("") { byte -> "%02x".format(byte) }

    private companion object {
        // A made-up title and position, as a file name.
        const val NAMED = "Morning-loop_51.5000_-0.1000.gpx"
    }
}

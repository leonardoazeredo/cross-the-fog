package codes.madera.crossfog.watch.link

import codes.madera.crossfog.link.ItemKind
import codes.madera.crossfog.link.ItemLedger
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

class UnqueuedWalksTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val logs = mutableListOf<String>()
    private val outboxDir get() = File(tmp.root, "outbox")
    private val linkDir get() = File(tmp.root, "link")
    private val gpxDir get() = File(tmp.root, "gpx").apply { mkdirs() }
    private val entriesFile get() = File(linkDir, WatchLinkNames.UNQUEUED_FILE)

    private fun gpxBytes(name: String): ByteArray? = File(gpxDir, name).takeIf { it.isFile }?.readBytes()

    private fun walks(read: (String) -> ByteArray? = ::gpxBytes) = UnqueuedWalks({ linkDir }, {}, read) { logs += it }

    private fun outbox(syncDir: (File) -> Unit = {}) = WatchOutbox(outboxDir, ItemLedger(MemoryLedger(), ItemKind.ACTIVITY), syncDir)

    private fun save(
        name: String,
        text: String,
    ): ByteArray = text.toByteArray().also { File(gpxDir, name).writeBytes(it) }

    private fun walk(
        name: String,
        gpx: ByteArray,
        id: String,
    ) = UnqueuedWalk(name, sha256Hex(gpx), id, "1.4.2")

    private fun WatchOutbox.queuedGpx() = next()?.gpx

    @Test
    fun aWalkIsQueuedByARetryUnderItsOwnIdAndVersionAndThenForgotten() {
        walks().put(walk("a.gpx", save("a.gpx", "<gpx>a</gpx>"), ID_A))
        // new instances over the same folders, as after a restart
        val walks = walks()
        val box = outbox()
        assertEquals(WaitingWalks(1), walks.waiting { box })
        walks.retry { box }
        walks.retry { box }
        assertEquals(1, box.queuedCount())
        val offer = box.next()!!
        assertEquals(listOf(ID_A, "1.4.2", "<gpx>a</gpx>"), listOf(offer.activityId, offer.encoderVersion, offer.gpx))
        assertEquals(WaitingWalks(0), walks.waiting { box })
        assertEquals("[]", entriesFile.readText())
    }

    @Test
    fun aSecondWalkIsQueuedWhenTheFirstKeepsFailing() {
        val walks = walks()
        walks.put(walk("a.gpx", save("a.gpx", "a"), ID_A))
        walks.put(walk("b.gpx", save("b.gpx", "b"), ID_B))
        // a folder where the first walk's temporary file goes: that add always fails
        File(outboxDir, "$ID_A.json.tmp").mkdirs()
        val box = outbox()
        walks.retry { box }
        assertEquals("b", box.queuedGpx())
        assertEquals(1, box.queuedCount())
        assertEquals(WaitingWalks(1), walks.waiting { box })
    }

    @Test
    fun aWalkWhoseFileIsGoneIsDroppedAndNothingIsQueued() {
        val walks = walks()
        walks.put(walk("a.gpx", "a".toByteArray(), ID_A))
        val box = outbox()
        walks.retry { box }
        assertEquals(0, box.queuedCount())
        assertEquals(WaitingWalks(0), walks().waiting { box })
    }

    @Test
    fun aDeletedFilesWalkGoesAtOnce() {
        val walks = walks()
        walks.put(walk("a.gpx", save("a.gpx", "a"), ID_A))
        walks.forget("a.gpx")
        assertEquals(WaitingWalks(0), walks.waiting { outbox() })
        assertEquals(WaitingWalks(0), walks().waiting { outbox() })
    }

    @Test
    fun removingAWalkLeavesANewerOneUnderTheSameName() {
        val walks = walks()
        val old = walk("a.gpx", "a".toByteArray(), ID_A)
        walks.put(old)
        walks.put(walk("a.gpx", "b".toByteArray(), ID_B))
        walks.remove(old)
        assertEquals(WaitingWalks(1), walks.waiting { outbox() })
    }

    @Test
    fun aRenamedWalkIsQueuedFromTheNewFileUnderItsId() {
        val walks = walks()
        walks.put(walk("a.gpx", save("a.gpx", "old title"), ID_A))
        walks.renamed("a.gpx", "b.gpx", save("b.gpx", "new title"))
        File(gpxDir, "a.gpx").delete()
        val box = outbox()
        walks().retry { box }
        assertEquals(ID_A, box.next()!!.activityId)
        assertEquals("new title", box.queuedGpx())
        assertEquals(1, box.queuedCount())
    }

    @Test
    fun aRenameWhoseEntryCannotBeWrittenIsKeptForThisRun() {
        val walks = walks()
        walks.put(walk("a.gpx", save("a.gpx", "old title"), ID_A))
        File(linkDir, "${WatchLinkNames.UNQUEUED_FILE}.tmp").mkdir()
        walks.renamed("a.gpx", "b.gpx", save("b.gpx", "new title"))
        File(gpxDir, "a.gpx").delete()
        val box = outbox()
        walks.retry { box }
        assertEquals(ID_A, box.next()!!.activityId)
        assertEquals("new title", box.queuedGpx())
    }

    @Test
    fun aFileRenamedOntoAFreedNameIsNotSentUnderTheOldWalksId() {
        val walks = walks()
        walks.put(walk("a.gpx", "the old walk".toByteArray(), ID_A))
        walks.renamed("imported.gpx", "a.gpx", save("a.gpx", "an imported file"))
        val box = outbox()
        walks.retry { box }
        assertEquals(0, box.queuedCount())
        assertEquals(WaitingWalks(0), walks.waiting { box })
    }

    @Test
    fun aWaitingWalkRenamedOntoAFreedNameIsQueuedOnceUnderItsOwnId() {
        val walks = walks()
        walks.put(walk("a.gpx", "the old walk".toByteArray(), ID_A))
        walks.put(walk("b.gpx", save("b.gpx", "b"), ID_B))
        walks.renamed("b.gpx", "a.gpx", save("a.gpx", "b, renamed"))
        File(gpxDir, "b.gpx").delete()
        val box = outbox()
        walks.retry { box }
        walks().retry { box }
        assertEquals(1, box.queuedCount())
        assertEquals(ID_B, box.next()!!.activityId)
    }

    @Test
    fun aRetryLeavesAloneAWalkWhoseFileIsBeingRenamedInPlace() {
        val walks = walks()
        walks.put(walk("a.gpx", save("a.gpx", "old title"), ID_A))
        val box = outbox()
        walks.whileRenaming("a.gpx") {
            val gpx = save("a.gpx", "new title")
            walks.retry { box }
            walks.renamed("a.gpx", "a.gpx", gpx)
        }
        walks.retry { box }
        assertEquals(ID_A, box.next()!!.activityId)
        assertEquals("new title", box.queuedGpx())
    }

    @Test
    fun aRenameThatFailsStopsHoldingItsWalk() {
        val walks = walks()
        walks.put(walk("a.gpx", save("a.gpx", "a"), ID_A))
        assertThrows(IllegalStateException::class.java) { walks.whileRenaming<Unit>("a.gpx") { error("no room") } }
        val box = outbox()
        walks.retry { box }
        assertEquals(1, box.queuedCount())
    }

    @Test
    fun aFileThatIsNotJsonReadsAsEmptyWithOneLine() {
        aDamagedFile("not json", "JSONException")
    }

    @Test
    fun aBadHashReadsAsEmptyWithOneLine() {
        aDamagedFile(entryText(sha256 = "x", id = ID_A), "IllegalArgumentException")
    }

    @Test
    fun aBadIdReadsAsEmptyWithOneLine() {
        aDamagedFile(entryText(sha256 = sha256Hex(byteArrayOf()), id = "../x"), "IllegalArgumentException")
    }

    private fun entryText(
        sha256: String,
        id: String,
    ) = """[{"file":"a.gpx","sha256":"$sha256","id":"$id","encoder":"v"}]"""

    private fun aDamagedFile(
        text: String,
        line: String,
    ) {
        linkDir.mkdirs()
        entriesFile.writeText(text)
        val walks = walks()
        assertEquals(WaitingWalks(0), walks.waiting { outbox() })
        walks.retry { outbox() }
        assertEquals(listOf(line), logs)
    }

    @Test
    fun aRetryRemovesTheEntryOfAWalkTheOutboxAlreadyHolds() {
        walks().put(walk("a.gpx", save("a.gpx", "a"), ID_A))
        val box = outbox()
        box.add("a".toByteArray(), "1.4.2", newId = { ID_A })
        // Reading the file would mean the walk is about to be added again.
        walks(read = { throw AssertionError("read") }).retry { box }
        assertEquals("[]", entriesFile.readText())
        assertEquals(1, box.queuedCount())
    }

    @Test
    fun aGpxThatCannotBeLookedAtIsNotAGoneOne() {
        val gpx = save("a.gpx", "a")
        val file = File(gpxDir, "a.gpx")
        assertArrayEquals(gpx, bytesIfPresent(file))
        assertNull(bytesIfPresent(File(gpxDir, "b.gpx")))
        assertTrue(gpxDir.setExecutable(false))
        assertThrows(IOException::class.java) { bytesIfPresent(file) }
        gpxDir.setExecutable(true)
    }

    @Test
    fun aWalkGivenUpIsSaidInOneLine() {
        val walks = walks()
        walks.put(walk("a.gpx", "a".toByteArray(), ID_A))
        walks.retry { outbox() }
        assertEquals(listOf("its file is gone or changed, so it is given up"), logs)
    }

    @Test
    fun theRenameStepsKeepTheWalkThroughARetryInBetween() =
        runBlocking {
            val walks = walks()
            walks.put(walk("a.gpx", save("a.gpx", "old title"), ID_A))
            val box = outbox()
            walks.renaming(
                fileName = "a.gpx",
                newFileName = "a.gpx",
                gpx = "new title".toByteArray(),
                write = {
                    save("a.gpx", "new title")
                    walks.retry { box }
                },
            ) {}
            walks.retry { box }
            assertEquals("new title", box.queuedGpx())
        }

    @Test
    fun aRenameWhoseWriteFailsLeavesTheWalkWithItsOldFile() =
        runBlocking {
            listOf("a.gpx" to ID_A, "b.gpx" to ID_B).forEach { (newName, id) ->
                val walks = walks()
                walks.put(walk("a.gpx", save("a.gpx", "old title $id"), id))
                val rename =
                    runCatching {
                        walks.renaming("a.gpx", newName, "new title".toByteArray(), write = { error("no room") }) {}
                    }
                assertEquals("no room", rename.exceptionOrNull()?.message)
                val box = WatchOutbox(File(tmp.root, "outbox-$id"), ItemLedger(MemoryLedger(), ItemKind.ACTIVITY), {})
                walks.retry { box }
                assertEquals("old title $id", box.queuedGpx())
            }
        }

    @Test
    fun aDeleteForgetsTheWalkOnlyWhenTheFileIsGone() =
        runBlocking {
            val walks = walks()
            walks.put(walk("a.gpx", save("a.gpx", "a"), ID_A))
            val file = File(gpxDir, "a.gpx")
            walks.deleting(file) {}
            assertEquals(WaitingWalks(1), walks.waiting { outbox() })
            walks.deleting(file) { file.delete() }
            assertEquals(WaitingWalks(0), walks.waiting { outbox() })
        }

    @Test
    fun anUnreadFileIsNotCountedAsNoWalks() {
        walks().put(walk("a.gpx", save("a.gpx", "a"), ID_A))
        assertTrue(entriesFile.setReadable(false))
        val walks = walks()
        assertEquals(WaitingWalks(0, allRead = false), walks.waiting { outbox() })
        walks.put(walk("b.gpx", save("b.gpx", "b"), ID_B))
        assertEquals(WaitingWalks(1, allRead = false), walks.waiting { outbox() })
        val box = outbox()
        walks.retry { box }
        assertEquals("b", box.queuedGpx())
        entriesFile.setReadable(true)
        assertEquals(WaitingWalks(1), walks.waiting { box })
    }

    @Test
    fun theLineShowsTheCountAndSaysWhenThereMayBeMore() {
        assertNull(WaitingWalks(0).shown())
        assertEquals("2", WaitingWalks(2).shown())
        assertEquals("2+", WaitingWalks(2, allRead = false).shown())
        assertEquals("?", WaitingWalks(0, allRead = false).shown())
    }

    /** Puts [first] on disk, then gives an instance whose first ask for the folder fails. */
    private fun unloadedOver(vararg first: UnqueuedWalk): UnqueuedWalks {
        first.forEach { walks().put(it) }
        var asked = false
        return UnqueuedWalks(
            {
                if (!asked) {
                    asked = true
                    throw IOException("no folder")
                }
                linkDir
            },
            {},
            ::gpxBytes,
        ) { logs += it }
    }

    private fun idsOnDisk(): Set<String> {
        val box = outbox()
        walks().retry { box }
        val queued = outboxDir.list().orEmpty()
        return queued.map { it.removeSuffix(".json") }.toSet()
    }

    @Test
    fun aWalkSavedAfterAFailedLoadDoesNotEraseTheOnesOnDisk() {
        val walks = unloadedOver(walk("a.gpx", save("a.gpx", "a"), ID_A))
        walks.put(walk("b.gpx", save("b.gpx", "b"), ID_B))
        assertEquals(setOf(ID_A, ID_B), idsOnDisk())
    }

    @Test
    fun aDeleteMadeWhileUnloadedIsNotUndoneByTheLoad() {
        val walks = unloadedOver(walk("a.gpx", save("a.gpx", "a"), ID_A), walk("b.gpx", save("b.gpx", "b"), ID_B))
        walks.forget("a.gpx")
        walks.put(walk("c.gpx", save("c.gpx", "c"), ID_C))
        assertEquals(setOf(ID_B, ID_C), idsOnDisk())
    }

    @Test
    fun aRenameMadeWhileUnloadedIsAppliedToTheWalkOnDisk() {
        val walks = unloadedOver(walk("a.gpx", save("a.gpx", "old title"), ID_A))
        walks.renamed("a.gpx", "b.gpx", save("b.gpx", "new title"))
        File(gpxDir, "a.gpx").delete()
        walks.put(walk("c.gpx", save("c.gpx", "c"), ID_C))
        assertEquals(setOf(ID_A, ID_C), idsOnDisk())
    }

    @Test
    fun aFailedReadWritesNothingAndIsTriedAgain() {
        aLoadThatFailsOnce(blocked = entriesFile) { it.setReadable(false) }
    }

    @Test
    fun aFolderThatCannotBeSearchedIsNotAMissingFile() {
        aLoadThatFailsOnce(blocked = linkDir) { it.setExecutable(false) }
    }

    private fun aLoadThatFailsOnce(
        blocked: File,
        block: (File) -> Boolean,
    ) {
        walks().put(walk("a.gpx", save("a.gpx", "a"), ID_A))
        val before = entriesFile.readText()
        assertTrue(block(blocked))
        val walks = walks()
        walks.put(walk("b.gpx", save("b.gpx", "b"), ID_B))
        blocked.setReadable(true)
        blocked.setExecutable(true)
        assertEquals(before, entriesFile.readText())
        walks.forget("nothing.gpx")
        assertEquals(setOf(ID_A, ID_B), idsOnDisk())
    }

    @Test
    fun anOutOfMemoryErrorInARetryIsContainedAndTheWalkStays() {
        val gpx = save("a.gpx", "a")
        walks().put(walk("a.gpx", gpx, ID_A))
        val box = outbox()
        walks(read = { throw OutOfMemoryError("big") }).retry { box }
        walks().retry { outbox(syncDir = { throw OutOfMemoryError("big") }) }
        assertEquals(WaitingWalks(1), walks().waiting { box })
        assertEquals(listOf("OutOfMemoryError", "OutOfMemoryError"), logs)
    }

    @Test
    fun noLineCarriesAFileNameAnIdOrTheGpx() {
        val walks = walks(read = { throw IOException("cannot read $it") })
        walks.put(walk("Secret Place.gpx", "<gpx>48.1</gpx>".toByteArray(), ID_A))
        File(linkDir, "${WatchLinkNames.UNQUEUED_FILE}.tmp").mkdir()
        walks.put(walk("Secret Place.gpx", "<gpx>48.2</gpx>".toByteArray(), ID_B))
        walks.retry { outbox() }
        assertTrue(logs.isNotEmpty())
        logs.forEach { line ->
            listOf("Secret", ID_A, ID_B, "gpx", "48.").forEach { assertFalse(line, line.contains(it)) }
        }
    }
}

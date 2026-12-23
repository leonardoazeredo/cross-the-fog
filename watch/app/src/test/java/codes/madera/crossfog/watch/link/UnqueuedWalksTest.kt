package codes.madera.crossfog.watch.link

import codes.madera.crossfog.link.ItemKind
import codes.madera.crossfog.link.ItemLedger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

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
        assertEquals(1, walks.waiting { box })
        walks.retry { box }
        walks.retry { box }
        assertEquals(1, box.queuedCount())
        val offer = box.next()!!
        assertEquals(listOf(ID_A, "1.4.2", "<gpx>a</gpx>"), listOf(offer.activityId, offer.encoderVersion, offer.gpx))
        assertEquals(0, walks.waiting { box })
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
        assertEquals(1, walks.waiting { box })
    }

    @Test
    fun aWalkWhoseFileIsGoneIsDroppedAndNothingIsQueued() {
        val walks = walks()
        walks.put(walk("a.gpx", "a".toByteArray(), ID_A))
        val box = outbox()
        walks.retry { box }
        assertEquals(0, box.queuedCount())
        assertEquals(0, walks().waiting { box })
    }

    @Test
    fun aDeletedFilesWalkGoesAtOnce() {
        val walks = walks()
        walks.put(walk("a.gpx", save("a.gpx", "a"), ID_A))
        walks.forget("a.gpx")
        assertEquals(0, walks.waiting { outbox() })
        assertEquals(0, walks().waiting { outbox() })
    }

    @Test
    fun removingAWalkLeavesANewerOneUnderTheSameName() {
        val walks = walks()
        val old = walk("a.gpx", "a".toByteArray(), ID_A)
        walks.put(old)
        walks.put(walk("a.gpx", "b".toByteArray(), ID_B))
        walks.remove(old)
        assertEquals(1, walks.waiting { outbox() })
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
        assertEquals(0, walks.waiting { box })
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
            File(gpxDir, "a.gpx").delete()
            walks.retry { box }
            walks.renamed("a.gpx", "a.gpx", save("a.gpx", "new title"))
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
    fun anEntriesFileThatDoesNotParseReadsAsEmptyWithOneLine() {
        linkDir.mkdirs()
        listOf("not json", """[{"file":"a.gpx","sha256":"x","id":"../x","encoder":"v"}]""").forEach { text ->
            entriesFile.writeText(text)
            logs.clear()
            val walks = walks()
            assertEquals(0, walks.waiting { outbox() })
            walks.retry { outbox() }
            assertEquals(1, logs.size)
        }
    }

    @Test
    fun anOutOfMemoryErrorInARetryIsContainedAndTheWalkStays() {
        val gpx = save("a.gpx", "a")
        walks().put(walk("a.gpx", gpx, ID_A))
        val box = outbox()
        walks(read = { throw OutOfMemoryError("big") }).retry { box }
        walks().retry { outbox(syncDir = { throw OutOfMemoryError("big") }) }
        assertEquals(1, walks().waiting { box })
        assertEquals(listOf("OutOfMemoryError", "OutOfMemoryError"), logs)
    }

    @Test
    fun noLineCarriesAFileNameAnIdOrTheGpx() {
        val walks = walks(read = { throw java.io.IOException("cannot read $it") })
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

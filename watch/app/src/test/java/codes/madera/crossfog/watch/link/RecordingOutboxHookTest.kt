package codes.madera.crossfog.watch.link

import codes.madera.crossfog.link.ItemKind
import codes.madera.crossfog.link.ItemLedger
import codes.madera.crossfog.watch.BuildConfig
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

class RecordingOutboxHookTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val logs = mutableListOf<String>()
    private var queued = 0
    private var onQueued: () -> Unit = {}

    private val outboxDir get() = File(tmp.root, "outbox")
    private val linkDir get() = File(tmp.root, "link")

    private fun box(syncDir: (File) -> Unit = {}) = WatchOutbox(outboxDir, ItemLedger(MemoryLedger(), ItemKind.ACTIVITY), syncDir)

    private fun gpxBytes(name: String): ByteArray? = File(tmp.root, "gpx/$name").takeIf { it.isFile }?.readBytes()

    private fun walks() = UnqueuedWalks({ linkDir }, {}, ::gpxBytes) { logs += it }

    private fun hook(
        outbox: () -> WatchOutbox,
        walks: UnqueuedWalks = walks(),
        version: String = "1.4.2",
    ) = RecordingOutboxHook(walks, outbox, version, onQueued = {
        queued++
        onQueued()
    }) { logs += it }

    /** Saves the file as the recorder does, then calls the hook. */
    private fun RecordingOutboxHook.save(
        name: String = "a.gpx",
        text: String = "<gpx>a</gpx>",
    ): Boolean {
        val bytes = text.toByteArray()
        File(tmp.root, "gpx").mkdirs()
        File(tmp.root, "gpx/$name").writeBytes(bytes)
        return onSaved(name, bytes, null)
    }

    private fun blockEntryWrites() = File(linkDir, "${WatchLinkNames.UNQUEUED_FILE}.tmp").mkdirs()

    private fun entryId(): String {
        val entries = JSONArray(File(linkDir, WatchLinkNames.UNQUEUED_FILE).readText())
        return entries.getJSONObject(0).getString("id")
    }

    /** An outbox that blocks the entries file once a walk has been renamed in, so the walk's removal fails. */
    private fun boxThatBlocksTheRemoval() =
        box(
            syncDir = { dir ->
                if (dir == outboxDir && outboxDir.list().orEmpty().any { it.endsWith(".json") }) blockEntryWrites()
            },
        )

    @Test
    fun aSavedRecordingIsQueuedWithTheEncodersVersionAndLeavesNoEntry() {
        val box = box()
        val walks = walks()
        assertTrue(hook({ box }, walks).save())
        val offer = box.next()!!
        assertEquals("1.4.2", offer.encoderVersion)
        assertEquals("<gpx>a</gpx>", offer.gpx)
        assertEquals(WaitingWalks(0), walks.waiting { box })
        assertEquals("[]", File(linkDir, WatchLinkNames.UNQUEUED_FILE).readText())
        assertTrue(logs.isEmpty())
    }

    @Test
    fun aWalkIsToldOnceItIsInTheOutboxAndNotWhenItIsNot() {
        val box = box()
        val inTheBox = mutableListOf<Int>()
        onQueued = { inTheBox += box.queuedCount() }
        assertTrue(hook({ box }).save())
        assertEquals(listOf(1), inTheBox)
        assertFalse(hook({ error("no link") }).save())
        assertEquals("one that is not queued", 1, queued)
    }

    /** A walk that is queued goes out later, so nothing is to be said of it to the user. */
    @Test
    fun aQueuedWalkIsQueuedWhateverComesOfTellingIt() {
        val box = box()
        onQueued = { throw OutOfMemoryError() }
        assertTrue(hook({ box }).save())
        assertEquals(1, box.queuedCount())
        assertEquals(listOf("OutOfMemoryError"), logs)
    }

    @Test
    fun aWalkTheFirstAddMissedIsQueuedOnceByARetryInTheSameRun() {
        aWalkTheFirstAddMissed(restart = false)
    }

    @Test
    fun aWalkTheFirstAddMissedIsQueuedOnceAfterARestart() {
        aWalkTheFirstAddMissed(restart = true)
    }

    private fun aWalkTheFirstAddMissed(restart: Boolean) {
        // a file where the directory should be: every write fails
        outboxDir.writeText("in the way")
        val walks = walks()
        val box = box()
        assertFalse(hook({ box }, walks).save())
        val id = entryId()
        assertEquals(WaitingWalks(1), walks.waiting { box })
        outboxDir.delete()
        val laterWalks = if (restart) walks() else walks
        val laterBox = if (restart) box() else box
        laterWalks.retry { laterBox }
        laterWalks.retry { laterBox }
        assertEquals(1, laterBox.queuedCount())
        val offer = laterBox.next()!!
        assertEquals(listOf(id, "1.4.2", "<gpx>a</gpx>"), listOf(offer.activityId, offer.encoderVersion, offer.gpx))
        assertEquals("[]", File(linkDir, WatchLinkNames.UNQUEUED_FILE).readText())
    }

    @Test
    fun aWalkWhoseEntryStayedIsNotCountedNorQueuedAgainWhileTheOutboxHoldsIt() {
        val box = boxThatBlocksTheRemoval()
        val walks = walks()
        assertTrue(hook({ box }, walks).save())
        assertEquals(WaitingWalks(0), walks.waiting { box })
        val id = entryId()
        val queued = File(outboxDir, "$id.json")
        queued.setLastModified(1_000)
        walks().retry { box() }
        assertEquals(1_000, queued.lastModified())
        box().setAside(id)
        walks().retry { box() }
        assertEquals(0, box().queuedCount())
        assertEquals(1, box().asideCount())
    }

    @Test
    fun aConfirmedWalkWhoseEntryStayedIsSentAgainOnlyAfterARestartAndUnderTheSameId() {
        val box = boxThatBlocksTheRemoval()
        val walks = walks()
        hook({ box }, walks).save()
        val id = entryId()
        box().delete(id)
        walks.retry { box() }
        assertEquals(0, box().queuedCount())
        walks().retry { box() }
        assertEquals(id, box().next()!!.activityId)
        assertEquals(1, box().queuedCount())
    }

    @Test
    fun aSyncThatThrowsAfterTheRenameStillAnswersIn() {
        outboxDir.mkdirs()
        val box = box(syncDir = { throw IOException("sync") })
        val walks = walks()
        assertTrue(hook({ box }, walks).save())
        assertEquals(WaitingWalks(0), walks.waiting { box })
        assertEquals("[]", File(linkDir, WatchLinkNames.UNQUEUED_FILE).readText())
        assertEquals(listOf("IOException"), logs)
    }

    @Test
    fun aLinkThatDoesNotBuildLeavesTheWalkCountedUntilARetryQueuesIt() {
        val ledger = ItemLedger(MemoryLedger(), ItemKind.ACTIVITY)
        val outbox = WatchOutbox(outboxDir, ledger, {})
        var builds = false
        val link = {
            check(builds) { "no preferences" }
            val routes = WatchRoutes(MemoryIndex(), { _, _ -> "" }, { false }, { true }, {}, {})
            WatchLink(outbox, ledger, routes, FilePinStore(linkDir, {}), { true })
        }
        val walks = walks()
        assertFalse(createRecordingHook(walks, onQueued = {}, log = { logs += it }, link = link).save())
        assertEquals(WaitingWalks(1), walks.waiting { link().outbox })
        walks.retry { link().outbox }
        assertEquals(WaitingWalks(1), walks().waiting { outbox })
        builds = true
        walks.retry { link().outbox }
        val offer = outbox.next()!!
        assertEquals("<gpx>a</gpx>", offer.gpx)
        val built = BuildConfig.VERSION_NAME.trim()
        assertEquals(built.ifEmpty { "unknown" }.take(64), offer.encoderVersion)
        assertEquals(WaitingWalks(0), walks.waiting { outbox })
    }

    @Test
    fun aWalkWhoseEntryCannotBeWrittenIsStillQueued() {
        blockEntryWrites()
        val box = box()
        val walks = walks()
        assertTrue(hook({ box }, walks).save())
        assertEquals(1, box.queuedCount())
        assertEquals(WaitingWalks(0), walks.waiting { box })
    }

    @Test
    fun aWalkThatFailsBothWritesIsCountedAndRetriedInTheSameRun() {
        blockEntryWrites()
        outboxDir.writeText("in the way")
        val box = box()
        val walks = walks()
        assertFalse(hook({ box }, walks).save())
        assertEquals(WaitingWalks(1), walks.waiting { box })
        outboxDir.delete()
        walks.retry { box }
        assertEquals("<gpx>a</gpx>", box.next()!!.gpx)
        assertEquals(WaitingWalks(0), walks.waiting { box })
    }

    @Test
    fun aLinkFolderThatDoesNotOpenStillLeavesTheWalkCountedAndRetried() {
        outboxDir.writeText("in the way")
        val walks = UnqueuedWalks({ throw IOException("no folder") }, {}, ::gpxBytes) { logs += it }
        val box = box()
        assertFalse(hook({ box }, walks).save())
        assertEquals(WaitingWalks(1, allRead = false), walks.waiting { box })
        outboxDir.delete()
        walks.retry { box }
        assertEquals("<gpx>a</gpx>", box.next()!!.gpx)
        assertEquals(WaitingWalks(0, allRead = false), walks.waiting { box })
    }

    @Test
    fun aSaveOverADamagedEntriesFileQueuesTheWalk() {
        linkDir.mkdirs()
        File(linkDir, WatchLinkNames.UNQUEUED_FILE).writeText("not json")
        val box = box()
        assertTrue(hook({ box }).save())
        assertEquals("<gpx>a</gpx>", box.next()!!.gpx)
        assertEquals("[]", File(linkDir, WatchLinkNames.UNQUEUED_FILE).readText())
        assertEquals(listOf("JSONException"), logs)
    }

    @Test
    fun aRecordingUnderANameWithAnEntryIsOneWalkUnderANewId() {
        aNameUsedAgain(entryWritable = true, retryBeforeHook = false)
    }

    @Test
    fun theSameWhenTheNewEntryCannotBeWrittenOverTheOldOne() {
        aNameUsedAgain(entryWritable = false, retryBeforeHook = false)
    }

    @Test
    fun theSameWhenARetryRunsBetweenTheSaveAndTheHook() {
        aNameUsedAgain(entryWritable = true, retryBeforeHook = true)
    }

    private fun aNameUsedAgain(
        entryWritable: Boolean,
        retryBeforeHook: Boolean,
    ) {
        outboxDir.writeText("in the way")
        val walks = walks()
        val box = box()
        hook({ box }, walks).save(text = "the old walk")
        val oldId = entryId()
        outboxDir.delete()
        if (!entryWritable) blockEntryWrites()
        val bytes = "the new walk".toByteArray()
        File(tmp.root, "gpx/a.gpx").writeBytes(bytes)
        if (retryBeforeHook) walks.retry { box }
        assertTrue(hook({ box }, walks).onSaved("a.gpx", bytes, sha256Hex(bytes)))
        walks.retry { box }
        walks().retry { box }
        assertEquals(1, box.queuedCount())
        assertEquals("the new walk", box.next()!!.gpx)
        assertNotEquals(oldId, box.next()!!.activityId)
    }

    @Test
    fun aFailedOutboxWriteIsLoggedByClassAndNeverReachesTheRecording() {
        outboxDir.writeText("in the way")
        val box = box()
        assertFalse(hook({ box }).save())
        // The write, then the question whether the walk got through: under a file in the way neither can be answered.
        assertEquals(2, logs.size)
        assertFalse(logs.any { it.contains("gpx") || it.contains("outbox") })
    }

    @Test
    fun anUnexpectedThrowFromTheOutboxIsAlsoContainedAndLoggedByClass() {
        assertFalse(hook({ throw IllegalStateException("secret place 48.1,11.5") }).save())
        assertEquals(listOf("IllegalStateException", "IllegalStateException"), logs)
    }

    @Test
    fun anErrorFromBuildingTheLinkIsContainedToo() {
        assertFalse(hook({ throw OutOfMemoryError("walk too big") }).save())
        assertEquals(listOf("OutOfMemoryError", "OutOfMemoryError"), logs)
    }

    @Test
    fun aBlankEncoderVersionStillQueuesTheWalk() {
        val box = box()
        hook({ box }, version = "  ").save()
        assertEquals("unknown", box.next()!!.encoderVersion)
    }

    @Test
    fun anEncoderVersionOverTheLimitIsCutNotRefused() {
        val box = box()
        hook({ box }, version = "v".repeat(100)).save()
        assertEquals(64, box.next()!!.encoderVersion.length)
    }
}

@file:Suppress("TooGenericExceptionCaught", "SwallowedException")

package codes.madera.crossfog.watch.link

import codes.madera.crossfog.link.ActivityOffer
import codes.madera.crossfog.link.ActivityOutbox
import codes.madera.crossfog.link.ItemLedger
import codes.madera.crossfog.link.Messages
import java.io.File
import java.nio.file.Files
import java.util.UUID

/**
 * The walks this watch recorded and the phone has not confirmed, one file per walk named by its id, in
 * the wire form of the offer so what is sent is exactly what was saved. It is separate from the GPX
 * list. A walk leaves the queue in one of two ways: the phone confirms it and it is deleted, or it keeps
 * failing and [WatchLinkEvents] moves it to `aside/`, where it stays readable and is never deleted.
 *
 * A confirmed walk whose file will not go has left the queue all the same: offered again it would go out
 * for ever in one session, ahead of the walks behind it. That is remembered in memory only, until the
 * file goes or [add] replaces it, so after a restart it is offered once more, and one the user has since
 * deleted on the phone comes back there.
 */
internal class WatchOutbox(
    private val dir: File,
    private val ledger: ItemLedger,
    private val syncDir: (File) -> Unit,
    private val deleteFile: (File) -> Boolean = File::delete,
    private val log: (String) -> Unit = {},
    private val readFile: (File) -> ByteArray = File::readBytes,
) : ActivityOutbox {
    private val asideDir get() = File(dir, WatchLinkNames.ASIDE_DIR)

    /** Confirmed walks whose file may still be there. */
    private val undeleted = mutableSetOf<String>()

    /**
     * Queues a recording under the id [newId] gives and returns it. A new id per save is what keeps a
     * recording that is saved twice from becoming one walk on the phone and a second one on top of it;
     * a later try of the same save passes the same id, which the phone then takes once.
     */
    @Synchronized
    fun add(
        gpx: ByteArray,
        encoderVersion: String,
        routeId: String? = null,
        newId: () -> String = { UUID.randomUUID().toString() },
    ): String {
        val id = newId()
        val offer = ActivityOffer(id, routeId, encoderVersion, String(gpx, Charsets.UTF_8))
        // A remembered delete would remove the new copy unsent. Forgotten only once that copy is in place, so
        // a failed add leaves the old one unoffered, and before the folder sync, which can throw after it.
        writeFileAtomically(dir, "$id$SUFFIX", Messages.encode(offer), syncDir) { undeleted -= id }
        return id
    }

    @Synchronized
    override fun next(): ActivityOffer? {
        undeleted.toList().forEach(::deleteConfirmed)
        // Asked again after each file that cannot be read, so one damaged file blocks none behind it and
        // the order among the others is still the ledger's.
        val remaining = queuedIds().toMutableList()
        var offer: ActivityOffer? = null
        while (offer == null && remaining.isNotEmpty()) {
            val id = ledger.prefer(remaining) ?: break
            remaining.remove(id)
            offer = readOffer(File(dir, "$id$SUFFIX"), id)
        }
        return offer
    }

    @Synchronized
    override fun delete(activityId: String) {
        deleteConfirmed(activityId)
        ledger.confirmed(activityId)
    }

    // Here only the delete itself or a file certainly gone ends the memory of it: a listing that fails reads as empty.
    private fun deleteConfirmed(activityId: String) {
        val file = File(dir, "$activityId$SUFFIX")
        val deleted =
            try {
                deleteFile(file)
            } catch (e: Exception) {
                false
            }
        if (deleted || Files.notExists(file.toPath())) {
            undeleted -= activityId
        } else if (undeleted.add(activityId)) {
            // Once per walk, not per retry. A fixed line: the id and the file name stay out of the log.
            log("a confirmed walk could not be deleted")
        }
    }

    /** Moves a walk out of the queue without deleting it, and forgets its counts. */
    @Synchronized
    fun setAside(activityId: String) {
        val file = File(dir, "$activityId$SUFFIX")
        if (file.isFile) {
            asideDir.mkdirs()
            if (!file.renameTo(File(asideDir, "$activityId$SUFFIX"))) throw java.io.IOException("cannot set the walk aside")
            syncDir(asideDir)
            syncDir(dir)
        }
        ledger.forget(activityId)
    }

    /** Whether this id's file is in the outbox or set aside, which is what tells a failed [add] from one that got through. */
    @Synchronized
    fun holds(activityId: String): Boolean =
        ID_PATTERN.matches(activityId) && (File(dir, "$activityId$SUFFIX").isFile || File(asideDir, "$activityId$SUFFIX").isFile)

    @Synchronized
    fun queuedCount(): Int = queuedIds().size

    @Synchronized
    fun asideCount(): Int = idsIn(asideDir).size

    private fun queuedIds(): List<String> =
        (idsIn(dir) - undeleted).sortedWith(compareBy({ File(dir, "$it$SUFFIX").lastModified() }, { it }))

    private fun idsIn(folder: File): List<String> =
        folder
            .listFiles { f -> f.isFile && f.name.endsWith(SUFFIX) }
            ?.map { it.name.removeSuffix(SUFFIX) }
            ?.filter { ID_PATTERN.matches(it) }
            ?: emptyList()

    private fun readOffer(
        file: File,
        id: String,
    ): ActivityOffer? =
        try {
            (Messages.parse(readFile(file)) as? ActivityOffer)?.takeIf { it.activityId == id }
        } catch (e: Exception) {
            null
        }

    internal companion object {
        private const val SUFFIX = ".json"
        val ID_PATTERN = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
    }
}

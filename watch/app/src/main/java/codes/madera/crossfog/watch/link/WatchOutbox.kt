@file:Suppress("TooGenericExceptionCaught", "SwallowedException")

package codes.madera.crossfog.watch.link

import codes.madera.crossfog.link.ActivityOffer
import codes.madera.crossfog.link.ActivityOutbox
import codes.madera.crossfog.link.ItemLedger
import codes.madera.crossfog.link.Messages
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.UUID

// Not isFile alone: that is also false when the question itself fails, as under a folder that cannot be searched.
private fun isThere(file: File): Boolean =
    when {
        file.isFile -> true
        file.exists() || Files.notExists(file.toPath()) -> false
        else -> throw IOException("cannot tell whether a walk is there")
    }

/**
 * The walks this watch recorded and the phone has not confirmed, one file per walk named by its id, in
 * the wire form of the offer so what is sent is exactly what was saved. It is separate from the GPX
 * list. A walk leaves the queue in one of two ways: the phone confirms it and it is deleted, or the phone
 * refuses it or it keeps failing and [WatchLinkEvents] has it moved to `aside/`, where it stays readable and
 * is never deleted.
 *
 * A confirmed walk whose file will not go has left the queue all the same: offered again it would go out
 * for ever in one session, ahead of the walks behind it. That is remembered in memory only, until the
 * file goes or [add] replaces it, so after a restart it is offered once more, and one the user has since
 * deleted on the phone comes back there.
 *
 * A walk that was to be moved aside and cannot be is left where it is and not offered, or it would hold up the
 * walks behind it. That is remembered in memory only, until a later move works, the file is certainly gone,
 * the phone confirms it or [add] replaces it.
 *
 * A walk whose file was read and does not hold its offer is damaged. It is not offered, stays where it is and counts
 * as not sent. That is found only when [next] reads it, so it too is remembered in memory only.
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

    /** Walks to be set aside that may still be in the queue's folder. */
    private val unmoved = mutableSetOf<String>()

    /** Walks whose file was read and does not hold their offer. */
    private val damaged = mutableSetOf<String>()

    /** Walks logged as not read. Apart from [damaged], so one found damaged later is logged for that too. */
    private val unread = mutableSetOf<String>()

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
        // A remembered delete would remove the new copy unsent, and a remembered move would set it aside. Forgotten
        // only once that copy is in place, so a failed add leaves the old one unoffered, and before the folder
        // sync, which can throw after it.
        writeFileAtomically(dir, "$id$SUFFIX", Messages.encode(offer), syncDir) {
            undeleted -= id
            unmoved -= id
            damaged -= id
            unread -= id
        }
        return id
    }

    @Synchronized
    override fun next(): ActivityOffer? {
        undeleted.toList().forEach(::deleteConfirmed)
        unmoved.toList().forEach(::setAside)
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
        // The phone has it, so it is no longer a walk that was not sent.
        unmoved -= activityId
        damaged -= activityId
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

    /**
     * Moves a walk out of the queue without deleting it, and forgets its counts. A move that fails does not
     * throw: the walk is remembered, its counts stay, and [next] tries again. A confirmed walk is not
     * remembered for that, since it has left the queue already.
     */
    @Synchronized
    fun setAside(activityId: String) {
        val file = File(dir, "$activityId$SUFFIX")
        try {
            if (!Files.notExists(file.toPath())) {
                asideDir.mkdirs()
                if (file.renameTo(File(asideDir, file.name))) {
                    syncDir(asideDir)
                    syncDir(dir)
                }
            }
        } catch (e: Exception) {
            // Where the file is now says whether the move worked: a sync can throw after it did.
        }
        if (Files.notExists(file.toPath())) {
            unmoved -= activityId
            ledger.forget(activityId)
        } else if (activityId !in undeleted && unmoved.add(activityId)) {
            // Once per walk, not per retry. A fixed line: the id and the file name stay out of the log.
            log("a walk could not be set aside")
        }
    }

    /**
     * Whether this id's file is in the outbox or set aside, which is what tells a failed [add] from one that
     * got through. Throws [IOException] when that cannot be told.
     */
    @Synchronized
    fun holds(activityId: String): Boolean =
        ID_PATTERN.matches(activityId) && (isThere(File(dir, "$activityId$SUFFIX")) || isThere(File(asideDir, "$activityId$SUFFIX")))

    @Synchronized
    fun queuedCount(): Int = queuedIds().size

    /** The walks not sent: those set aside, those still to be moved there and the damaged ones, each id once. */
    @Synchronized
    fun asideCount(): Int {
        val stillThere = damaged.filterNot { Files.notExists(File(dir, "$it$SUFFIX").toPath()) }
        return (idsIn(asideDir) + unmoved + stillThere).toSet().size
    }

    private fun queuedIds(): List<String> =
        (idsIn(dir) - undeleted - unmoved).sortedWith(compareBy({ File(dir, "$it$SUFFIX").lastModified() }, { it }))

    private fun idsIn(folder: File): List<String> =
        folder
            .listFiles { f -> f.isFile && f.name.endsWith(SUFFIX) }
            ?.map { it.name.removeSuffix(SUFFIX) }
            ?.filter { ID_PATTERN.matches(it) }
            ?: emptyList()

    private fun readOffer(
        file: File,
        id: String,
    ): ActivityOffer? {
        val line =
            try {
                val bytes = readFile(file)
                val why =
                    try {
                        val offer = Messages.parse(bytes) as? ActivityOffer
                        if (offer?.activityId == id) {
                            // Repaired from outside: a walk that is offered must not count as not sent too.
                            damaged -= id
                            return offer
                        }
                        "not its own offer"
                    } catch (e: Exception) {
                        e.javaClass.simpleName
                    }
                "a queued walk is damaged: $why".takeIf { damaged.add(id) }
            } catch (e: Exception) {
                // A read that failed says nothing about what the file holds.
                "a queued walk was not read: ${e.javaClass.simpleName}".takeIf { unread.add(id) }
            } catch (e: OutOfMemoryError) {
                // Lack of memory can pass, so the walk stays queued as it is;
                // thrown, it would be first again every session.
                "a queued walk was not read: ${e.javaClass.simpleName}".takeIf { unread.add(id) }
            }
        line?.let(log)
        return null
    }

    internal companion object {
        private const val SUFFIX = ".json"
        val ID_PATTERN = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
    }
}

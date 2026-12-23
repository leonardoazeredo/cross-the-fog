@file:Suppress("TooGenericExceptionCaught", "SwallowedException")

package codes.madera.crossfog.watch.link

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest

/** A saved recording the outbox may not hold: its GPX file, those bytes' hash, and the id it is sent under. */
internal data class UnqueuedWalk(
    val fileName: String,
    val sha256: String,
    val activityId: String,
    val encoderVersion: String,
)

internal fun sha256Hex(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

/**
 * The walks still to be put in the outbox, one per GPX file name. They are kept apart from [WatchLink],
 * since a link that cannot be built is one of the reasons a walk ends up here. The copy in memory is the
 * truth for this run: a write that fails costs only what a restart would remember. Nothing here throws,
 * because a save, a rename, a delete and the app's start all call it, and only error classes are logged
 * (a file name can hold a place name). Where both locks are taken, this one comes before the outbox's.
 *
 * [dir] is asked for at each use, inside the guard: the folder failing to open is one of those reasons
 * too. [read] gives a GPX file's bytes, or null when the file is gone.
 */
internal class UnqueuedWalks(
    private val dir: () -> File,
    private val syncDir: (File) -> Unit,
    private val read: (fileName: String) -> ByteArray?,
    private val log: (String) -> Unit,
) {
    private val entries: MutableMap<String, UnqueuedWalk> by lazy { load() }
    private val renaming = mutableListOf<String>()

    /** Replaces any walk under the same name: that file is gone. */
    @Synchronized
    fun put(walk: UnqueuedWalk) {
        entries[walk.fileName] = walk
        save()
    }

    /** Removes [walk] unless its name has been given another entry since it was read. */
    @Synchronized
    fun remove(walk: UnqueuedWalk) {
        if (entries.remove(walk.fileName, walk)) save()
    }

    /** The user deleted the file. */
    @Synchronized
    fun forget(fileName: String) {
        if (entries.remove(fileName) != null) save()
    }

    /** The walk follows its file to the new name and content. */
    @Synchronized
    fun renamed(
        fileName: String,
        newFileName: String,
        gpx: ByteArray,
    ) = guarded {
        val walk = entries[fileName] ?: return@guarded
        val moved = walk.copy(fileName = newFileName, sha256 = sha256Hex(gpx))
        entries.remove(fileName)
        entries[newFileName] = moved
        save()
    }

    /**
     * Runs a rename of [fileName] with its walk left alone by [retry]: a rename that keeps the name
     * deletes the file before it moves the new one in. No lock is held while [block] runs.
     */
    inline fun <T> whileRenaming(
        fileName: String,
        block: () -> T,
    ): T {
        beginRename(fileName)
        try {
            return block()
        } finally {
            endRename(fileName)
        }
    }

    @Synchronized
    fun beginRename(fileName: String) {
        renaming.add(fileName)
    }

    @Synchronized
    fun endRename(fileName: String) {
        renaming.remove(fileName)
    }

    /** How many walks are neither queued nor set aside. One counts when the link cannot be asked. */
    fun waiting(outbox: () -> WatchOutbox): Int =
        snapshot().count { walk ->
            try {
                !outbox().holds(walk.activityId)
            } catch (e: Throwable) {
                true
            }
        }

    /** Tries each walk once. The lock is taken per walk, so a save or a delete waits for one at most. */
    fun retry(outbox: () -> WatchOutbox) = snapshot().forEach { walk -> guarded { retryOne(walk, outbox) } }

    @Synchronized
    private fun retryOne(
        walk: UnqueuedWalk,
        outbox: () -> WatchOutbox,
    ) {
        if (entries[walk.fileName] != walk || walk.fileName in renaming) return
        val box = outbox()
        if (!box.holds(walk.activityId)) {
            val gpx = read(walk.fileName)
            // Another file may have the name by now; it is never sent under this walk's id.
            if (gpx != null && sha256Hex(gpx) == walk.sha256) box.add(gpx, walk.encoderVersion, newId = { walk.activityId })
        }
        remove(walk)
    }

    @Synchronized
    private fun snapshot(): List<UnqueuedWalk> = entries.values.toList()

    // Throwable: a walk is big to read and copy, and running out of memory must cost only this try.
    private inline fun guarded(block: () -> Unit) {
        try {
            block()
        } catch (e: Throwable) {
            log(e.javaClass.simpleName)
        }
    }

    private fun load(): MutableMap<String, UnqueuedWalk> {
        val walks = mutableMapOf<String, UnqueuedWalk>()
        guarded {
            val file = File(dir(), WatchLinkNames.UNQUEUED_FILE)
            if (!file.isFile) return@guarded
            val array = JSONArray(file.readText(Charsets.UTF_8))
            val parsed = (0 until array.length()).map { parse(array.getJSONObject(it)) }
            parsed.forEach { walks[it.fileName] = it }
        }
        return walks
    }

    private fun parse(json: JSONObject): UnqueuedWalk {
        val walk = UnqueuedWalk(json.getString(FILE), json.getString(SHA256), json.getString(ID), json.getString(ENCODER))
        require(walk.fileName.isNotEmpty() && walk.fileName == File(walk.fileName).name)
        require(SHA_PATTERN.matches(walk.sha256) && WatchOutbox.ID_PATTERN.matches(walk.activityId))
        require(walk.encoderVersion.length in 1..MAX_VERSION)
        return walk
    }

    private fun save() =
        guarded {
            val array = JSONArray()
            entries.values.forEach {
                val json = JSONObject()
                json.put(FILE, it.fileName)
                json.put(SHA256, it.sha256)
                json.put(ID, it.activityId)
                json.put(ENCODER, it.encoderVersion)
                array.put(json)
            }
            writeFileAtomically(dir(), WatchLinkNames.UNQUEUED_FILE, array.toString().toByteArray(Charsets.UTF_8), syncDir)
        }

    companion object {
        const val MAX_VERSION = 64
        private const val FILE = "file"
        private const val SHA256 = "sha256"
        private const val ID = "id"
        private const val ENCODER = "encoder"
        private val SHA_PATTERN = Regex("[0-9a-f]{64}")
    }
}

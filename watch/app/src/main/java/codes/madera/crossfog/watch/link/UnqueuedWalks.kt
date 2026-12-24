@file:Suppress("TooGenericExceptionCaught", "SwallowedException")

package codes.madera.crossfog.watch.link

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.security.MessageDigest

/** A saved recording the outbox may not hold: its GPX file, those bytes' hash, and the id it is sent under. */
internal data class UnqueuedWalk(
    val fileName: String,
    val sha256: String,
    val activityId: String,
    val encoderVersion: String,
)

/** How many walks wait. [allRead] is false while the entries file cannot be read, so there may be more. */
internal data class WaitingWalks(
    val count: Int,
    val allRead: Boolean = true,
) {
    /** What the Link row puts in its line, or null when there is no line to show. */
    fun shown(): String? =
        when {
            !allRead -> if (count == 0) "?" else "$count+"
            count == 0 -> null
            else -> count.toString()
        }
}

internal fun sha256Hex(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

/** The file's bytes, or null only when there is no such file: a failure to find out throws. */
internal fun bytesIfPresent(file: File): ByteArray? =
    try {
        Files.readAllBytes(file.toPath())
    } catch (e: NoSuchFileException) {
        null
    }

/**
 * The walks still to be put in the outbox, one per GPX file name. They are kept apart from [WatchLink],
 * since a link that cannot be built is one of the reasons a walk ends up here. The copy in memory is the
 * truth for this run: a write that fails costs only what a restart would remember. While the file cannot
 * be read nothing is written over it; each use reads it again, and what was changed meanwhile is then
 * applied to what it held. A save, a rename, a delete and the app's start all call this, so it throws
 * nothing of its own ([whileRenaming] and the functions below it pass on their block's error), and no
 * log line names a file or an id (a file name can hold a place name). Where both locks are taken, this
 * one comes before the outbox's.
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
    private val entries = mutableMapOf<String, UnqueuedWalk>()
    private var loaded = false

    /** The changes made before the file could be read, in order. */
    private val unread = mutableListOf<(MutableMap<String, UnqueuedWalk>) -> Unit>()
    private val renaming = mutableListOf<String>()

    /** Replaces any walk under the same name: that file is gone. */
    @Synchronized
    fun put(walk: UnqueuedWalk) =
        change { walks ->
            walks[walk.fileName] = walk
            true
        }

    /** Removes [walk] unless its name has been given another entry since it was read. */
    @Synchronized
    fun remove(walk: UnqueuedWalk) = change { it.remove(walk.fileName, walk) }

    /** The user deleted the file. */
    @Synchronized
    fun forget(fileName: String) = change { it.remove(fileName) != null }

    /** The walk follows its file to the new name and content. */
    @Synchronized
    fun renamed(
        fileName: String,
        newFileName: String,
        gpx: ByteArray,
    ) = guarded {
        val sha256 = sha256Hex(gpx)
        change { walks ->
            val walk = walks.remove(fileName)
            if (walk != null) walks[newFileName] = walk.copy(fileName = newFileName, sha256 = sha256)
            walk != null
        }
    }

    /**
     * Runs a rename of [fileName] with its walk left alone by [retry]: after a rename that keeps the name
     * the file has a new hash before the walk does, and [retry] would give the walk up. No lock is held
     * while [block] runs.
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

    /**
     * Renames the file of a walk: [write] puts [gpx] under [newFileName], then [finish] removes the old file
     * unless the name is kept. A [write] that fails leaves the walk with its old file.
     */
    suspend fun <T> renaming(
        fileName: String,
        newFileName: String,
        gpx: ByteArray,
        write: suspend () -> Unit,
        finish: suspend () -> T,
    ): T =
        whileRenaming(fileName) {
            write()
            renamed(fileName, newFileName, gpx)
            finish()
        }

    /** Deletes [file]; its walk is forgotten only if the file is then certainly gone. */
    suspend fun deleting(
        file: File,
        delete: suspend () -> Unit,
    ) {
        delete()
        // Off the main thread: a retry may hold the entries while it reads a walk.
        withContext(Dispatchers.IO) {
            if (Files.notExists(file.toPath())) forget(file.name)
        }
    }

    /** How many walks are neither queued nor set aside. One counts when the link cannot be asked. */
    fun waiting(outbox: () -> WatchOutbox): WaitingWalks {
        val (walks, allRead) = snapshot()
        val count =
            walks.count { walk ->
                try {
                    !outbox().holds(walk.activityId)
                } catch (e: Throwable) {
                    true
                }
            }
        return WaitingWalks(count, allRead)
    }

    /** Tries each walk once. The lock is taken per walk, so a save or a delete waits for one at most. */
    fun retry(outbox: () -> WatchOutbox) = snapshot().first.forEach { walk -> guarded { retryOne(walk, outbox) } }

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
            if (gpx != null && sha256Hex(gpx) == walk.sha256) {
                box.add(gpx, walk.encoderVersion, newId = { walk.activityId })
            } else {
                log("its file is gone or changed, so it is given up")
            }
        }
        remove(walk)
    }

    @Synchronized
    private fun snapshot(): Pair<List<UnqueuedWalk>, Boolean> {
        load()
        return entries.values.toList() to loaded
    }

    /** Applies [edit], which answers whether it changed anything, and writes the result. */
    private fun change(edit: (MutableMap<String, UnqueuedWalk>) -> Boolean) {
        load()
        val changed = edit(entries)
        if (!loaded) {
            unread.add { edit(it) }
            // Asked again at once: after a passing failure the change is then on disk before anything else runs.
            load()
        } else if (changed) {
            save()
        }
    }

    private fun load() {
        if (loaded) return
        val walks = readFile() ?: return
        unread.forEach { it(walks) }
        entries.clear()
        entries.putAll(walks)
        loaded = true
        if (unread.isNotEmpty()) save()
        unread.clear()
    }

    // Throwable: a walk is big to read and copy, and running out of memory must cost only this try.
    private inline fun guarded(block: () -> Unit) {
        try {
            block()
        } catch (e: Throwable) {
            log(e.javaClass.simpleName)
        }
    }

    /** The walks on disk, or null when the file could not be read, which is not the same as there being none. */
    private fun readFile(): MutableMap<String, UnqueuedWalk>? {
        var walks: MutableMap<String, UnqueuedWalk>? = null
        guarded {
            val bytes = bytesIfPresent(File(dir(), WatchLinkNames.UNQUEUED_FILE))
            walks = if (bytes == null) mutableMapOf() else parseFile(String(bytes, Charsets.UTF_8))
        }
        return walks
    }

    // A file that does not parse never will, so it reads as no walks and the next write replaces it.
    private fun parseFile(text: String): MutableMap<String, UnqueuedWalk> =
        try {
            val array = JSONArray(text)
            (0 until array.length()).map { parse(array.getJSONObject(it)) }.associateByTo(mutableMapOf()) { it.fileName }
        } catch (e: JSONException) {
            log(e.javaClass.simpleName)
            mutableMapOf()
        } catch (e: IllegalArgumentException) {
            log(e.javaClass.simpleName)
            mutableMapOf()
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

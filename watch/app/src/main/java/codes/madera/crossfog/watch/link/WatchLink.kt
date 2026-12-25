@file:Suppress("TooGenericExceptionCaught", "SwallowedException")

package codes.madera.crossfog.watch.link

import codes.madera.crossfog.link.ItemLedger
import codes.madera.crossfog.link.PinStore
import java.security.UnrecoverableKeyException
import java.util.UUID

/** What the settings row says. */
internal data class WatchLinkStatus(
    val paired: Boolean,
    val asideWalks: Int,
)

/**
 * Takes a saved recording into the outbox. The recording is already on the watch when this runs, so
 * whatever goes wrong here (a full disk, a bug) is logged by class and goes no further: saving a walk
 * must never fail on the link. The walk is written down under its id before the first try, so that a
 * retry sends it under the same one. [outbox] is where the link is first built, so a failure there is
 * contained as well. [onQueued] is called once the walk is in it, and its failure too is contained: the walk
 * is queued all the same.
 */
internal class RecordingOutboxHook(
    private val walks: UnqueuedWalks,
    private val outbox: () -> WatchOutbox,
    encoderVersion: String,
    private val onQueued: () -> Unit,
    private val log: (String) -> Unit,
) {
    // The offer takes at most 64 characters, and a build with no name is still a walk worth sending.
    private val version = encoderVersion.trim().ifEmpty { "unknown" }.take(UnqueuedWalks.MAX_VERSION)

    /** Whether the walk is in the outbox. [sha256] is the saved file's hash when the writer gave one. */
    fun onSaved(
        fileName: String,
        gpx: ByteArray,
        sha256: String?,
    ): Boolean {
        val id = UUID.randomUUID().toString()
        var walk: UnqueuedWalk? = null
        guarded {
            walk = UnqueuedWalk(fileName, sha256 ?: sha256Hex(gpx), id, version).also(walks::put)
        }
        var queued = false
        guarded {
            outbox().add(gpx, version, newId = { id })
            queued = true
        }
        // An add can throw with the walk already in: the folder is synced after the rename.
        if (!queued) guarded { queued = outbox().holds(id) }
        if (queued) {
            walk?.let { guarded { walks.remove(it) } }
            guarded(onQueued)
        }
        return queued
    }

    // Throwable: a walk is big to copy, and an out-of-memory here must not undo a recording already saved.
    private inline fun guarded(block: () -> Unit) {
        try {
            block()
        } catch (e: Throwable) {
            log(e.javaClass.simpleName)
        }
    }
}

/**
 * The watch's half of the link that does not need a radio: the walks waiting for the phone, the routes
 * it may send, the ledger, and the pairing state. Nothing here can pair or reach a phone; [status]
 * says so by reading what is stored. Sessions and pairing must use this [pins]: [status] clears a pin whose
 * key is gone under its monitor, which another instance would not share.
 */
internal class WatchLink(
    val outbox: WatchOutbox,
    ledger: ItemLedger,
    val routes: WatchRoutes,
    val pins: PinStore,
    private val identityPresent: () -> Boolean,
) {
    val events = WatchLinkEvents(ledger, outbox)

    /** Paired is a pin together with the Keystore key it was made for; a pin whose key is gone is cleared. */
    fun status(): WatchLinkStatus = WatchLinkStatus(paired = pairedAsFarAsKnown(), asideWalks = asideWalks())

    private fun asideWalks(): Int =
        try {
            outbox.asideCount()
        } catch (e: Exception) {
            0
        }

    /**
     * For a caller to whom a failure must not read as "not paired", as it does in [status]: it throws when the pin or
     * the key cannot be looked at. It throws for a pin with no key too, and unlike [status] leaves the pin where it is.
     */
    fun isPaired(): Boolean =
        when {
            pins.get() == null -> false
            identityPresent() -> true
            // On Android 10 and 11 a Keystore that cannot be reached answers like one without the key.
            else -> throw UnrecoverableKeyException("the key of the pairing is not there")
        }

    private fun pairedAsFarAsKnown(): Boolean =
        try {
            when {
                pins.get() == null -> false
                identityPresent() -> true
                // Asked again there, because a pairing may have made its key and stored its pin since the first answer.
                pins.clearIfStale { !identityPresent() } -> false
                else -> pins.get() != null
            }
        } catch (e: Exception) {
            // Not knowing is not unpairing, and a clear that failed may have left the pin: the next read asks again.
            false
        }
}

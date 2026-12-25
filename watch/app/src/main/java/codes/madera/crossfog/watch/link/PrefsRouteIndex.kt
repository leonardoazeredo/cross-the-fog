package codes.madera.crossfog.watch.link

import android.content.Context
import android.net.ConnectivityManager
import android.net.nsd.NsdManager
import android.util.Log
import codes.madera.crossfog.link.ItemKind
import codes.madera.crossfog.link.ItemLedger
import codes.madera.crossfog.watch.BuildConfig
import codes.madera.crossfog.watch.core.service.transfer.runtime.TransferLockManager
import codes.madera.crossfog.watch.data.repository.GpxRepositoryImpl
import kotlinx.coroutines.runBlocking
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException

/** Route id -> revision and file, kept in preferences; a write that cannot be committed is an error, not a silent loss. */
internal class PrefsRouteIndex(
    context: Context,
) : RouteIndex {
    private val prefs = context.getSharedPreferences(WatchLinkNames.ROUTES_PREFS, Context.MODE_PRIVATE)

    override fun get(routeId: String): RouteEntry? {
        val parts = prefs.getString(routeId, null)?.split(' ') ?: return null
        return if (parts.size == 2) RouteEntry(parts[0], parts[1]) else null
    }

    override fun put(
        routeId: String,
        entry: RouteEntry,
    ) {
        if (!prefs.edit().putString(routeId, "${entry.revision} ${entry.file}").commit()) throw IOException("cannot index the route")
    }
}

/**
 * Builds the watch's link from the app's own directories and the GPX repository the routes land in.
 *
 * @param identityPresent whether the key of the pairing is there. Without it the link's status takes the watch for
 *   unpaired and clears the pin, and the hand-off looks for no phone, so whoever pairs with a key of another name must say so
 *   here.
 */
internal fun createWatchLink(
    context: Context,
    gpxRepository: GpxRepositoryImpl,
    onRouteSaved: () -> Unit,
    identityPresent: () -> Boolean = { WatchKeystoreIdentity.exists() },
): WatchLink {
    val linkDir = context.getDir(WatchLinkNames.LINK_DIR, Context.MODE_PRIVATE)
    val ledger = ItemLedger(FileLedgerStore(linkDir, ::fsyncDirectory), ItemKind.ACTIVITY)
    val outbox =
        WatchOutbox(
            context.getDir(WatchLinkNames.OUTBOX_DIR, Context.MODE_PRIVATE),
            ledger,
            ::fsyncDirectory,
            log = { line -> Log.w(TAG, line) },
        )
    val routes =
        WatchRoutes(
            index = PrefsRouteIndex(context),
            // The save runs on the link's own thread, which waits for the answer before confirming the route.
            write = { name, bytes ->
                runBlocking { gpxRepository.saveGpxFileAtomic(name, ByteArrayInputStream(bytes), {}, bytes.size.toLong()) }
            },
            fileExists = { name -> File(runBlocking { gpxRepository.absolutePathForFileName(name) }).isFile },
            isReadable = { bytes -> gpxIsReadable(bytes, context.cacheDir) },
            onSaved = onRouteSaved,
            log = { errorClass -> Log.w(TAG, "a saved route: $errorClass") },
        )
    return WatchLink(
        outbox = outbox,
        ledger = ledger,
        routes = routes,
        pins = FilePinStore(linkDir, ::fsyncDirectory),
        identityPresent = identityPresent,
    )
}

/**
 * Builds nothing of the link: [link] is called once the user opens the pairing screen, off the main thread, as is
 * [phoneReplaced].
 */
internal fun createWatchPairing(
    context: Context,
    phoneReplaced: () -> Unit,
    link: () -> WatchLink,
): WatchPairing =
    WatchPairing(
        pins = { link().pins },
        identity = keystoreIdentity(),
        requestWifi = { limitMs, onLost ->
            WifiHold(context.getSystemService(ConnectivityManager::class.java), limitMs, onLost)
        },
        phoneReplaced = phoneReplaced,
        clock = ElapsedClock,
        log = { line -> Log.w(TAG, line) },
    )

/**
 * Touches neither the disk, the key, the network nor the link: each is for the attempt's thread.
 *
 * @param recording whether a walk is being recorded, or may be.
 */
internal fun createWatchHandOff(
    context: Context,
    recording: () -> Boolean,
    link: () -> WatchLink,
): WatchHandOff {
    val log: (String) -> Unit = { line -> Log.w(TAG, line) }
    return WatchHandOff(
        link = link,
        loadIdentity = { WatchKeystoreIdentity.load() },
        requestWifi = { limitMs, onLost ->
            AndroidWifiRequest(WifiHold(context.getSystemService(ConnectivityManager::class.java), limitMs, onLost)) { network ->
                NsdDiscovery(context.getSystemService(NsdManager::class.java), network, log)
            }
        },
        wakeLock = AttemptWakeLock(TransferLockManager(context)),
        multicastLock = SearchMulticastLock(context),
        addresses = FileAddressStore({ context.getDir(WatchLinkNames.LINK_DIR, Context.MODE_PRIVATE) }, ::fsyncDirectory),
        recording = recording,
        clock = ElapsedClock,
        log = log,
    )
}

/** The entries of the walks not in the outbox yet, kept beside the link's files and built without the link. */
internal fun createUnqueuedWalks(
    context: Context,
    gpxRepository: GpxRepositoryImpl,
): UnqueuedWalks =
    UnqueuedWalks(
        dir = { context.getDir(WatchLinkNames.LINK_DIR, Context.MODE_PRIVATE) },
        syncDir = ::fsyncDirectory,
        read = { name -> bytesIfPresent(File(runBlocking { gpxRepository.absolutePathForFileName(name) })) },
        log = { errorClass -> Log.w(TAG, "a waiting walk: $errorClass") },
    )

/**
 * The hook the recorder calls once a walk is saved. It resolves the link inside its own guard, so
 * building the link for the first time cannot fail the save either. Only the class of a failure is
 * logged: a message could carry a place name.
 */
internal fun createRecordingHook(
    walks: UnqueuedWalks,
    onQueued: () -> Unit,
    log: (String) -> Unit = { errorClass -> Log.w(TAG, "a saved recording: $errorClass") },
    link: () -> WatchLink,
): RecordingOutboxHook = RecordingOutboxHook(walks, { link().outbox }, BuildConfig.VERSION_NAME, onQueued, log)

private const val TAG = "WatchLink"

package codes.madera.crossfog.platform

import android.app.Activity
import android.content.Intent
import android.util.Log
import android.net.Uri
import expo.modules.kotlin.Promise
import expo.modules.kotlin.exception.CodedException
import expo.modules.kotlin.exception.toCodedException
import expo.modules.kotlin.functions.Coroutine
import expo.modules.kotlin.functions.Queues
import expo.modules.kotlin.modules.Module
import expo.modules.kotlin.modules.ModuleDefinition
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

class PlatformModule : Module() {
  private val context by lazy {
    appContext.reactContext ?: throw CodedException("ERR_NO_CONTEXT", "no Android context", null)
  }
  private val keys by lazy { Keys(context) }

  // Both stores live in noBackupFilesDir for the same reason as the database key: a restored copy
  // would be undecryptable.
  private val stagingDir by lazy { File(context.noBackupFilesDir, StoredNames.STAGING_DIR) }
  private val outboxDir by lazy { File(context.noBackupFilesDir, StoredNames.OUTBOX_DIR) }
  private val stagingKey by lazy { keys.stagingKey(listOf(stagingDir, outboxDir)) }
  // One instance per directory for the process, so a transport service writing these directories
  // shares the module's lock instead of racing it.
  private val staging by lazy { processStagingStores.forDir(stagingDir, StoreKind.STAGING, { stagingKey }, ::fsyncDirectory) }
  private val outbox by lazy { processStagingStores.forDir(outboxDir, StoreKind.OUTBOX, { stagingKey }, ::fsyncDirectory) }

  // What this module hears of the process's one PhoneLink, while it is the newest. An event sent with no
  // page is lost. The stores make good activityStaged when the app's JS starts and linkStatus at each page load, but
  // nothing repeats routeSaved or routeSetAside.
  private val receiver: LinkEmit = { name, payload -> sendEvent(name, payload) }

  // A getter, so it is made inside the call that uses it. Every one that does makes it in `coded`, so a
  // failure to make it is answered like any other staging failure.
  private val link: PhoneLink
    get() = processPhoneLink.link { emit ->
      PhoneLink(staging, outbox, File(context.noBackupFilesDir, StoredNames.LINK_DIR), ::fsyncDirectory, keystoreLinkIdentity, log, emit = emit)
    }

  private val saveAs by lazy { SaveAs(context.contentResolver, context.cacheDir) }
  private val saveAsRequest = SaveAsRequest()

  override fun definition() = ModuleDefinition {
    Name("Platform")

    Events("activityStaged", "linkStatus", "routeSaved", "routeSetAside")

    // Nothing is made here: a throw would keep the modules after this one from getting their OnCreate.
    OnCreate { processPhoneLink.register(receiver) }

    OnDestroy { processPhoneLink.unregister(receiver) }

    AsyncFunction("getDatabaseKeyHex") { keyCall { keys.databaseKey().toHex() } }

    // Only for a restore from the lost or unreadable state, where the old database cannot be read by
    // any key; JS calls it once the database built with this key is in place.
    AsyncFunction("replaceLostDatabaseKey") { keyHex: String ->
      keyCall {
        val dek = databaseKeyFromHex(keyHex)
        try {
          keys.replaceLostDatabaseKey(dek)
        } finally {
          dek.fill(0)
        }
      }
    }

    // Only when no database file exists and the key is lost or unreadable (or already fresh, which
    // drops nothing that works); Keys refuses otherwise.
    AsyncFunction("resetKeys") { keyCall { keys.resetKeys() } }

    // The system "save as" picker; the answer is the new document's URI, or null when the user backs out. On the main
    // thread, so that the current activity cannot change between the look and the start.
    AsyncFunction("createDocument") { name: String, mime: String, promise: Promise ->
      val done: (Result<String?>) -> Unit = { result ->
        result.fold({ promise.resolve(it) }, { promise.reject(it.toCodedException()) })
      }
      saveAsRequest.start(done, screenEnds = { appContext.throwingActivity.isFinishing }) { requestCode ->
        val intent = Intent(Intent.ACTION_CREATE_DOCUMENT)
          .addCategory(Intent.CATEGORY_OPENABLE)
          .setType(mime)
          .putExtra(Intent.EXTRA_TITLE, name)
        appContext.throwingActivity.startActivityForResult(intent, requestCode)
      }
    }.runOnQueue(Queues.MAIN)

    // Heard here also when the answer goes to an activity that Android has made again since the start.
    OnActivityResult { _, (requestCode, resultCode, data) ->
      saveAsRequest.answer(requestCode, resultCode == Activity.RESULT_OK, data?.data?.toString())
    }

    // The destroyed activity is still the current one here. Only a finishing one ends the wait.
    OnActivityDestroys { saveAsRequest.activityDestroyed(appContext.currentActivity?.isFinishing == true) }

    AsyncFunction("copyToUri") Coroutine { sourcePath: String, uri: String ->
      withContext(Dispatchers.IO) { saveAs.copyToUri(sourcePath, Uri.parse(uri)).toDouble() }
    }

    AsyncFunction("displayNameOf") Coroutine { uri: String ->
      withContext(Dispatchers.IO) { saveAs.displayName(Uri.parse(uri)) }
    }

    AsyncFunction("copyFromUri") Coroutine { uri: String, destPath: String ->
      withContext(Dispatchers.IO) {
        val r = saveAs.copyFromUri(Uri.parse(uri), destPath)
        mapOf("size" to r.size.toDouble(), "head" to r.head.toHex())
      }
    }

    // The SQLite directory is expo-sqlite's default; a name with a separator is refused so the call reads
    // only a database file there. Fixed text on failure: the key never reaches a message.
    AsyncFunction("databaseFileIsShort") Coroutine { name: String ->
      if (name.isEmpty() || name.any { it == '/' || it == '\\' } || name == "." || name == "..") {
        throw CodedException(INVALID_ARGUMENT, "not a database file name", null)
      }
      withContext(Dispatchers.IO) {
        keyCall {
          val key = keys.databaseKey()
          try {
            DatabaseHeader.isShort(File(File(context.filesDir, StoredNames.SQLITE_DIR), name), key)
          } finally {
            key.fill(0)
          }
        }
      }
    }

    AsyncFunction("keyState") { keyCall { keys.keyState().wire } }

    AsyncFunction("keyPresence") { keyCall { keys.keyPresence().wire } }

    // Nothing looks for the watch yet, so nothing is ever reachable; "paired" needs a pin and the identity key it was made for.
    AsyncFunction("status") { statusCall(log) { link.state } }

    // The scanned text holds the pairing code and is never logged or echoed.
    AsyncFunction("pair") Coroutine { qr: String -> pairWatchCall(log, { link.pairing::pair }, qr) }

    // Makes no link: without one no pairing runs.
    AsyncFunction("cancelPair") { processPhoneLink.ifMade()?.pairing?.cancel() }

    AsyncFunction("unpair") { coded(log) { link.state.unpair() } }

    AsyncFunction("pendingActivities") { pendingActivitiesCall(log, stagingDir) { staging } }

    // Counted on its own because an unreadable item is neither listed nor deleted, so without the
    // count the page would never learn it exists.
    AsyncFunction("unreadableActivities") { unreadableActivitiesCall(log, stagingDir) { staging } }

    // Removes the outbox routes that cannot be opened (sealed before a lost staging alias, say) or that cannot be
    // read or looked up now, and returns how many it removed, so the page can tell the user to send them again.
    AsyncFunction("discardUnreadableRoutes") { discardUnreadableRoutesCall(log) { outbox } }

    AsyncFunction("readActivity") { id: String ->
      val bytes = coded(log) { staging.read(id) }
        ?: throw CodedException(NOT_FOUND, "no staged activity with that id", null)
      String(bytes, Charsets.UTF_8)
    }

    AsyncFunction("release") { id: String -> coded(log) { staging.release(id) } }

    AsyncFunction("queueRoute") { routeJson: String ->
      coded(log) {
        val bytes = routeJson.toByteArray(Charsets.UTF_8)
        link.routes.queue(Frames.parseRouteOffer(bytes).routeId, bytes)
      }
    }

    View(QrScanView::class) {
      Events("onScanned", "onOtherQr", "onCameraFailed")

      OnViewDestroys { view: QrScanView -> view.destroyed() }
    }

    debugFunctions { bytes -> coded(log) { stageActivity(bytes) } }
  }

  /** The one way an activity enters the staging store; the event follows the durable write. */
  private fun stageActivity(bytes: ByteArray) {
    link.sink.store(Frames.parseActivityOffer(bytes))
  }

  private inline fun <T> keyCall(block: () -> T): T =
    try {
      block()
    } catch (e: Exception) {
      val failure = keyCallFailure(e)
      // No cause is attached: a provider exception anywhere in the chain may name the file that
      // holds the key. Keys' two exceptions are routine outcomes with fixed text, so only other
      // classes are logged, by class name alone.
      if (e !is KeyLostException && e !is KeyRefusedException) {
        Log.w(TAG, "keyCall failed: ${e.javaClass.simpleName}")
      }
      throw CodedException(failure.code, failure.message, null)
    }

  internal companion object {
    private const val TAG = "Platform"

    // Here and not in the instance: the process's PhoneLink keeps it, and must not keep a module alive.
    val log: (String) -> Unit = { Log.w(TAG, it) }
  }
}

internal fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }

// The message never repeats the text: it is key material.
internal fun databaseKeyFromHex(hex: String): ByteArray {
  require(hex.length == Keys.DATABASE_KEY_BYTES * 2 && hex.all { it in '0'..'9' || it in 'a'..'f' }) {
    "malformed database key"
  }
  return ByteArray(Keys.DATABASE_KEY_BYTES) { i -> hex.substring(i * 2, i * 2 + 2).toInt(16).toByte() }
}

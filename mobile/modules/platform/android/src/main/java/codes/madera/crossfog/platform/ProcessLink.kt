package codes.madera.crossfog.platform

import android.content.Context
import android.os.SystemClock
import android.util.Log
import codes.madera.crossfog.link.Clock
import java.io.File
import javax.crypto.SecretKey

/** Goes on while the phone sleeps, and does not jump when the time is set. */
internal object ElapsedClock : Clock {
  override fun nowMillis() = SystemClock.elapsedRealtime()
}

/**
 * The folders of the link under the app's no-backup folder, and the stores in two of them. Outside of backups for the same
 * reason as the database key: a restored copy would be undecryptable. Nothing is looked up before its first use, and what
 * throws then is tried again at the next.
 *
 * @param sealKey the key of both stores, given their folders. It may make one.
 */
internal class LinkStores(
  noBackupDir: () -> File,
  sealKey: (sealedDirs: List<File>) -> SecretKey,
  stores: StagingStores = processStagingStores,
  val syncDir: (File) -> Unit = ::fsyncDirectory,
) {
  val stagingDir by lazy { File(noBackupDir(), StoredNames.STAGING_DIR) }
  private val outboxDir by lazy { File(noBackupDir(), StoredNames.OUTBOX_DIR) }
  val linkDir by lazy { File(noBackupDir(), StoredNames.LINK_DIR) }
  private val key by lazy { sealKey(listOf(stagingDir, outboxDir)) }

  // One instance per directory for the process, so the link's sessions share the module's lock instead of racing it.
  val staging by lazy { stores.forDir(stagingDir, StoreKind.STAGING, { key }, syncDir) }
  val outbox by lazy { stores.forDir(outboxDir, StoreKind.OUTBOX, { key }, syncDir) }
}

/** The one way the app's [PhoneLink] is built, so that no pairing and no unpair can miss [listening]. */
internal fun phoneLinkFor(
  stores: LinkStores,
  identity: LinkIdentity,
  listening: PhoneListening,
  log: (String) -> Unit,
  emit: LinkEmit,
) = PhoneLink(
  stores.staging, stores.outbox, stores.linkDir, stores.syncDir, identity, log,
  onPairing = listening::pairingMayHaveChanged,
  onUnpair = listening::unpairAsked,
  emit = emit,
)

/**
 * What this process has one of for the phone's watch: the stores, the [PhoneListening] and, through [processPhoneLink], the
 * [PhoneLink]. The app's start and the module both take it from [of], and whoever is first makes it. It outlives them, so it
 * holds the application's context and nothing of an activity or a module.
 *
 * It is made on the main thread, before the first activity. So the making only puts objects together: a file, the Keystore
 * and the network wait for the first use, which is on another thread.
 */
internal class ProcessLink private constructor(context: Context) {
  private val app = context.applicationContext

  val stores = LinkStores({ app.noBackupFilesDir }, { sealedDirs -> Keys(app).stagingKey(sealedDirs) })

  val listening = PhoneListening(::link, KeystoreIdentity::load, { tell -> watchPhoneWifi(app, tell) }, ElapsedClock, log)

  /** Made at the first call that succeeds; it may block and throw. */
  fun link(): PhoneLink = processPhoneLink.link { emit -> phoneLinkFor(stores, keystoreLinkIdentity, listening, log, emit) }

  companion object {
    @Volatile private var made: ProcessLink? = null

    val log: (String) -> Unit = { Log.w("Platform", it) }

    fun of(context: Context): ProcessLink = made ?: synchronized(this) { made ?: ProcessLink(context).also { made = it } }
  }
}

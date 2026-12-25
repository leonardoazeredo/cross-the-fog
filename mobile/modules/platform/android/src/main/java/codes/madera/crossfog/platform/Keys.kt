package codes.madera.crossfog.platform

import android.content.Context
import android.os.Looper
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import android.system.ErrnoException
import android.util.Log
import java.io.File
import java.io.IOException
import java.security.UnrecoverableKeyException
import java.security.KeyStore
import java.security.SecureRandom
import javax.crypto.AEADBadTagException
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

/**
 * The database key was created once but its wrapped file or Keystore key is gone or unreadable.
 * `loss` says which: PERMANENT is a failure no later read can fix (a bad tag, an invalidated Keystore
 * key, a key of the wrong length), which `keyState()` reads as unreadable; ABSENT is a file or a Keystore
 * key that is not there, which `keyState()` reads as lost; MAY_RECOVER is a failure that may pass on a
 * later read. A restore or a reset may replace a key in the first two states, never one that only
 * failed to read this time (on Android 10 and 11 with the limit that `keyPresence()` names). One field, so
 * a loss cannot be both permanent and absent.
 */
class KeyLostException(
  message: String,
  cause: Throwable? = null,
  val loss: KeyLoss = KeyLoss.MAY_RECOVER,
) : Exception(message, cause)

enum class KeyLoss { MAY_RECOVER, ABSENT, PERMANENT }

/**
 * The key's state forbids the call (a key that works or may on a later read, no key to
 * replace, or a database file that exists). The one failure JS reads as ERR_INVALID_STATE; any
 * other IllegalStateException is a failure, not a refusal.
 */
class KeyRefusedException(message: String) : IllegalStateException(message)

/**
 * FRESH: neither the Keystore key nor the file. LOST: exactly one of them. UNREADABLE: both, but the
 * key can never be read (bad tag, invalidated Keystore key, wrong length). EXISTING: both, and a read
 * just now did not fail for good (a later one may still fail, e.g. on a busy Keystore); also the file
 * beside a Keystore that failed when asked for its key. With no file such a Keystore gives no state: the
 * failure goes out.
 */
enum class KeyState(val wire: String) {
  FRESH("fresh"),
  EXISTING("existing"),
  LOST("lost"),
  UNREADABLE("unreadable"),
}

/**
 * Keys that must stay reachable from Kotlin while JS is not running, so they live here and not in
 * expo-secure-store. JS touches only the database key, through PlatformModule: it reads it, hands
 * in a new one in place of a lost or unreadable one, and drops such a key when no database exists.
 */
class Keys(
  context: Context,
  // expo-sqlite's default directory; the history database lives there as crossfog.db.
  private val sqliteDir: File = File(context.filesDir, StoredNames.SQLITE_DIR),
  // A seam for the test of a Keystore that fails or finds no key: every look for the key-encryption key or the
  // staging key goes through it.
  private val readKek: ((String) -> SecretKey?)? = null,
  // A seam for the tests on the JVM, which has no Android Keystore to make the key-encryption key in.
  private val makeKek: ((String) -> SecretKey)? = null,
  // A seam for the test of a folder that cannot be synced.
  private val syncDir: (File) -> Unit = ::fsyncDirectory,
  // Takes an error's class or a fixed line, never a message: that can name the key's file.
  private val log: (String) -> Unit = { Log.w(TAG, it) },
  // A seam for the test of a Keystore that refuses to drop its entry. Last, so a trailing lambda binds to it.
  private val deleteAlias: ((String) -> Unit)? = null,
) {
  // noBackupFilesDir is outside Auto Backup and device transfer; a restored file would be undecryptable.
  internal val databaseKeyFile = File(File(context.noBackupFilesDir, StoredNames.KEY_DIR), StoredNames.DATABASE_KEY_FILE)

  private val keyStore = KeyStore.getInstance(PROVIDER).apply { load(null) }

  fun keyState(): KeyState = synchronized(LOCK) {
    when (val present = presence()) {
      KeyState.EXISTING -> stateOfPresentKey { readDatabaseKey().fill(0) }
      else -> present
    }
  }

  /**
   * Which halves are present, without unwrapping the database key: FRESH, LOST or (both present)
   * EXISTING, which may still be unreadable. A caller that is about to read the key anyway uses
   * this and asks `keyState()` only when that read fails, so a start unwraps the key once.
   *
   * A Keystore that fails has not said that its key is gone. Beside the file that reads EXISTING, and the read of the
   * key says what is wrong; with no file the failure goes out, here and from `keyState()` and `databaseKey()`. On
   * Android 10 and 11 that is not certain: `getKey` answers null there also when its lookup fails, which cannot be told
   * from a key that is gone, so such a moment still reads LOST beside the file and FRESH without it. From 12 on it throws.
   *
   * A key file that cannot be looked up throws IOException, here and from every other call on the database key.
   */
  fun keyPresence(): KeyState = synchronized(LOCK) { presence() }

  // Only the file in its place counts: what a write leaves under a temporary name was never a usable key.
  private fun presence(): KeyState = presenceOf(isKeyFileThere(databaseKeyFile)) { look(KEK_ALIAS) }

  fun databaseKey(): ByteArray = synchronized(LOCK) {
    when (presence()) {
      KeyState.FRESH -> createDatabaseKey()
      KeyState.LOST -> throw KeyLostException(
        if (isKeyFileThere(databaseKeyFile)) "the Keystore key is missing" else "the database key file is missing",
        loss = KeyLoss.ABSENT,
      )
      else -> {
        // A write that was stopped after its move, or whose clean-up failed too, leaves a key that reads and that a
        // power cut can still take.
        try {
          syncKeyFolders()
        } catch (e: Exception) {
          log("key folder not synced: ${(e.cause ?: e).javaClass.simpleName}")
          // This may be the only key of the database that is there, which a failed sync must not keep shut.
          if (!databaseExists()) throw e
        }
        readDatabaseKey()
      }
    }
  }

  /**
   * Keeps `dek` as the database key in place of a key that is lost or unreadable. Refuses any other
   * state: replacing a key that still works would make the database it protects unreadable. The caller
   * builds the new database with `dek` first, so a failed build never costs the old key.
   *
   * Nothing is dropped first: the new Keystore key and the new file each take the place of the old one. So when no new
   * Keystore key can be made, a key that only seemed lost (Android 10 and 11, see `keyPresence()`) can still be there.
   * A failure after that leaves no usable key: the old file, which nothing opens any more, stays unless the new one had
   * already replaced it. The state then reads as lost, unreadable or fresh, and openHistory treats each as a lost key
   * while the database file exists. It reads as existing only when the new file is in place and neither half of the
   * key could be dropped again.
   *
   * A Keystore that cannot say which state it is changes nothing: beside the key file the state reads as existing, so
   * the call is refused, and with no file the Keystore's failure goes out.
   */
  fun replaceLostDatabaseKey(dek: ByteArray): Unit = synchronized(LOCK) {
    require(dek.size == DATABASE_KEY_BYTES) { "database key has the wrong length" }
    refuseUnless(keyState().replaceable) { "the database key is neither lost nor unreadable" }
    storeDatabaseKey(dek)
  }

  /**
   * Drops a lost or unreadable database key so the next `databaseKey()` mints a new one. Refuses
   * while a database file exists, which only the old key may open, and refuses a key that still
   * works or may work on a later read. A fresh state is accepted and only loses what a write left under a
   * temporary name.
   * A key file or database file that cannot be looked up before the drop throws, and nothing is dropped.
   * Throws when the Keystore key or its file survives, or when the Keystore cannot say so, since the
   * state would then not read fresh; JS gets that as an unavailable key.
   */
  fun resetKeys(): Unit = synchronized(LOCK) {
    refuseUnless(!databaseExists()) { "a database file exists" }
    val state = keyState()
    refuseUnless(state.replaceable || state == KeyState.FRESH) {
      "the database key is in the existing state"
    }
    val dropFailure = discardDatabaseKey()
    val left = try {
      presence()
    } catch (e: Exception) {
      // The same Keystore's failure to drop the entry may be the one that tells more.
      if (dropFailure != null) e.addSuppressed(dropFailure)
      throw e
    }
    if (left != KeyState.FRESH) {
      throw IllegalStateException("the old database key could not be dropped", dropFailure)
    }
  }

  private fun databaseExists() = DATABASE_FILES.any { isKeyFileThere(File(sqliteDir, it)) }

  // Under a file where a folder belongs nothing can be, though the system does not answer "absent" there.
  private fun isKeyFileThere(file: File) =
    file.parentFile?.isFile != true && isThere(file, "cannot tell whether a file of the key is there")

  // Returns the Keystore's failure instead of throwing: resetKeys checks that nothing is left and attaches the
  // failure to what it throws.
  private fun discardDatabaseKey(): Exception? {
    val failure = dropKek()
    databaseKeyFile.delete()
    // The second is what AtomicFile left, which wrote the file in earlier versions.
    for (suffix in listOf(".tmp", ".new")) File(databaseKeyFile.path + suffix).delete()
    return failure
  }

  private fun dropKek(): Exception? =
    try {
      (deleteAlias ?: keyStore::deleteEntry)(KEK_ALIAS)
      null
    } catch (e: Exception) {
      e
    }

  /**
   * The staging Keystore entry, minted when the Keystore has none. Unlike the database key, a lost one
   * is replaced: refusing would turn away every walk the watch hands over from now on. Items sealed
   * under the lost entry cannot be read under the new one; they stay on disk, the staging ones are
   * counted by `readStagedActivities` (outbox ones are not), and a replacement that finds a `.bin`
   * in `sealedDirs` logs a fixed line with no file name.
   *
   * A Keystore that throws makes no new entry, and neither does a folder of `sealedDirs` that cannot be listed. On
   * Android 10 and 11 `getKey` also answers null when its lookup fails, so with a `.bin` waiting it is asked twice, a
   * pause apart. That makes the window smaller and does not close it: a Keystore that fails at both looks and works
   * again right after still loses those items.
   *
   * The pause holds the lock, so every other call of this class waits for it (the link's identity takes no part in
   * the lock), and so do the callers of a store or a link that is being made with this key. On the main thread there is
   * no pause, only the second look; the module's own calls run on Expo's queue and `Dispatchers.IO`, never there.
   */
  fun stagingKey(sealedDirs: List<File> = emptyList()): SecretKey = synchronized(LOCK) {
    findOrMakeStagingKey(
      read = { look(STAGING_ALIAS) },
      itemsWait = { sealedDirs.any { dir -> filesIn(dir).any { it.name.endsWith(".bin") } } },
      pause = { if (!Looper.getMainLooper().isCurrentThread) Thread.sleep(KEYSTORE_RETRY_PAUSE_MS) },
    ) { itemsLost ->
      if (itemsLost) log("staging alias was missing; items staged before it cannot be read")
      generateKey(STAGING_ALIAS)
    }
  }

  private fun createDatabaseKey(): ByteArray =
    ByteArray(DATABASE_KEY_BYTES).also {
      SecureRandom().nextBytes(it)
      storeDatabaseKey(it)
    }

  private fun storeDatabaseKey(dek: ByteArray) {
    val kek = (makeKek ?: ::generateKey)(KEK_ALIAS)
    var inPlace = false
    try {
      writeFileAtomically(
        databaseKeyFile.parentFile!!,
        databaseKeyFile.name,
        KeyWrap(kek, KEK_ALIAS).wrap(dek),
        syncDir = ::syncKeyFolder,
      ) { inPlace = true }
    } catch (e: Exception) {
      // An alias without its file reads as a lost key; a failed write must not leave one behind.
      dropKek()?.let {
        e.addSuppressed(it)
        log("new Keystore key not dropped: ${it.javaClass.simpleName}")
      }
      // Nor the new file, which a power cut can still take: beside an alias that could not be dropped it reads as a
      // key that was kept.
      if (inPlace && !databaseKeyFile.delete()) log("new key file not dropped")
      throw e
    }
  }

  /**
   * Makes the key file's place last through a power cut. The folder above is synced each time: when an earlier write
   * failed or was stopped after it made the key's folder, nothing else syncs that folder's own entry.
   */
  private fun syncKeyFolders() {
    val dir = databaseKeyFile.parentFile!!
    syncKeyFolder(dir.parentFile!!)
    syncKeyFolder(dir)
  }

  private fun syncKeyFolder(folder: File) {
    try {
      syncDir(folder)
    } catch (e: ErrnoException) {
      throw IOException("cannot sync the folder of the key", e)
    }
  }

  private fun readDatabaseKey(): ByteArray {
    val kek = readKekOrLost { look(KEK_ALIAS) }
    return unwrapDatabaseKey(kek, KEK_ALIAS, databaseKeyFile.readBytes())
  }

  private fun look(alias: String): SecretKey? =
    if (readKek != null) readKek(alias) else existingKey(keyStore, alias)

  private fun generateKey(alias: String): SecretKey {
    // No user authentication and no StrongBox: a biometric change must not brick the database,
    // and StrongBox is slower and absent on many phones.
    val spec = KeyGenParameterSpec.Builder(
      alias,
      KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
    )
      .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
      .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
      .setKeySize(256)
      .build()
    return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, PROVIDER)
      .apply { init(spec) }
      .generateKey()
  }

  internal companion object {
    // Shared by every instance: they all use the same Keystore aliases and the same db.key.v1, so a
    // per-instance lock would not serialize two first runs racing on them.
    private val LOCK = Any()
    private const val PROVIDER = "AndroidKeyStore"
    private const val TAG = "Platform"
    const val KEK_ALIAS = "crossfog.kek.v1"
    const val STAGING_ALIAS = "crossfog.staging.v1"
    const val LINK_IDENTITY_ALIAS = "crossfog.link.identity.v1"
    const val DATABASE_KEY_BYTES = 32
    // The live file and the copy a restore keeps until the new one opens, matching
    // LIVE_DB and REPLACED_DB in src/backup/replace.ts. crossfog.restoring.db is left
    // out on purpose: a restore deletes and rebuilds it, and a half-built one protects nothing.
    private val DATABASE_FILES = listOf("crossfog.db", "crossfog.replaced.db")
  }
}

private inline fun refuseUnless(allowed: Boolean, message: () -> String) {
  if (!allowed) throw KeyRefusedException(message())
}

private val KeyState.replaceable get() = this == KeyState.LOST || this == KeyState.UNREADABLE

/**
 * The key under `alias`, null when there is none; throws when the Keystore fails. Not `containsAlias`: that answers
 * false for a Keystore that fails, as for a key that is not there.
 */
internal fun existingKey(store: KeyStore, alias: String): SecretKey? = store.getKey(alias, null) as SecretKey?

/**
 * Which halves are there, from whether the `file` is and one `read` of the Keystore key. Only a null from `read` says
 * that its half is gone: a failure is a Keystore that cannot say. Beside the file it counts as there, since "gone" would
 * let a good key be replaced. With no file it goes out: neither FRESH nor LOST is known to be true, and a restore that
 * took it for LOST would swap its file in for a key that the same Keystore then cannot keep. An `Error` (out of memory)
 * always goes out.
 */
internal fun presenceOf(file: Boolean, read: () -> SecretKey?): KeyState {
  val key = try {
    read() != null
  } catch (e: Exception) {
    if (!file) throw e
    true
  }
  return when {
    !key && !file -> KeyState.FRESH
    key && file -> KeyState.EXISTING
    else -> KeyState.LOST
  }
}

/**
 * The key `read` finds, or the one `make` makes. With an item waiting that only the old key opens (`itemsWait`), a
 * null is read once more after `pause`, and `make` is told that the item is lost. A `read` that throws goes out, so
 * nothing is made.
 */
internal fun findOrMakeStagingKey(
  read: () -> SecretKey?,
  itemsWait: () -> Boolean,
  pause: () -> Unit,
  make: (itemsLost: Boolean) -> SecretKey,
): SecretKey {
  read()?.let { return it }
  val waiting = itemsWait()
  if (waiting) {
    pause()
    read()?.let { return it }
  }
  return make(waiting)
}

/**
 * The state of a key whose file and Keystore key are both present, from one `read` of it. Only a
 * failure for good is UNREADABLE and a Keystore that now has no key LOST; anything that may
 * pass on a later read (a repeated UnrecoverableKeyException, a busy Keystore) stays EXISTING, so it
 * never lets the key be replaced.
 */
internal fun stateOfPresentKey(read: () -> Unit): KeyState =
  try {
    read()
    KeyState.EXISTING
  } catch (e: KeyLostException) {
    when (e.loss) {
      KeyLoss.PERMANENT -> KeyState.UNREADABLE
      KeyLoss.ABSENT -> KeyState.LOST
      KeyLoss.MAY_RECOVER -> KeyState.EXISTING
    }
  } catch (e: Exception) {
    KeyState.EXISTING
  }

/**
 * The database key in `blob`, or a KeyLostException with loss PERMANENT when it can never unwrap under `kek`.
 * Only the failures caught below and the length check mean the key can never unwrap; anything else
 * (a busy Keystore) propagates because it may succeed on retry.
 */
internal fun unwrapDatabaseKey(kek: SecretKey, alias: String, blob: ByteArray): ByteArray {
  val dek = try {
    KeyWrap(kek, alias).unwrap(blob)
  } catch (e: AEADBadTagException) {
    throw KeyLostException("database key file does not match the Keystore key", e, loss = KeyLoss.PERMANENT)
  } catch (e: KeyPermanentlyInvalidatedException) {
    throw KeyLostException("Keystore key was invalidated", e, loss = KeyLoss.PERMANENT)
  }
  if (dek.size != Keys.DATABASE_KEY_BYTES) {
    dek.fill(0)
    throw KeyLostException("database key has the wrong length", loss = KeyLoss.PERMANENT)
  }
  return dek
}

internal const val KEYSTORE_RETRY_PAUSE_MS = 200L

/**
 * The key-encryption key `read` returns, or KeyLostException. UnrecoverableKeyException may also
 * be transient, so that failure is read once more after `pause` before it is reported as
 * KeyLostException. That exception's loss is MAY_RECOVER, so `keyState()` still reads EXISTING and
 * nothing replaces the key: replacing one that still works would make the database unreadable.
 * A null from `read` (no Keystore key) is KeyLostException with loss
 * ABSENT, which `keyState()` reads as LOST.
 * Only `unwrapDatabaseKey` marks a failure permanent. Any other failure propagates unchanged; one
 * on the retry carries the first UnrecoverableKeyException as suppressed.
 */
internal fun readKekOrLost(
  pause: () -> Unit = { Thread.sleep(KEYSTORE_RETRY_PAUSE_MS) },
  read: () -> SecretKey?,
): SecretKey {
  val kek = try {
    read()
  } catch (first: UnrecoverableKeyException) {
    pause()
    try {
      read()
    } catch (e: UnrecoverableKeyException) {
      e.addSuppressed(first)
      throw KeyLostException("Keystore key cannot be used", e)
    } catch (e: Exception) {
      e.addSuppressed(first)
      throw e
    }
  }
  return kek ?: throw KeyLostException("Keystore key is missing", loss = KeyLoss.ABSENT)
}

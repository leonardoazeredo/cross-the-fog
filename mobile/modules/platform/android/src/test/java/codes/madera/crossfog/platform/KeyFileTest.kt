package codes.madera.crossfog.platform

import android.content.ContextWrapper
import android.system.ErrnoException
import java.io.File
import java.io.IOException
import java.security.KeyStoreException
import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec
import kotlin.random.Random
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeFalse
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * What a write of the database key leaves when one of its steps fails, and what the next start reads then: every
 * [keys] is a new [Keys] over the same files and the same Keystore entry. `KeysTest` has the real Keystore.
 */
class KeyFileTest {
  @get:Rule val tmp = TemporaryFolder()

  private val noBackup get() = File(tmp.root, "no_backup")
  private val sqlite get() = File(tmp.root, "sqlite")
  private val dir get() = File(noBackup, StoredNames.KEY_DIR)
  private val file get() = File(dir, StoredNames.DATABASE_KEY_FILE)
  private val temporary get() = File(dir, "${StoredNames.DATABASE_KEY_FILE}.tmp")
  private val replacement = ByteArray(32) { (it + 1).toByte() }

  private var entry: SecretKey? = null
  private var keystoreAnswers = true
  private var dropFails = false
  private val synced = mutableListOf<File>()
  private val logged = mutableListOf<String>()
  private var onSync: (File) -> Unit = {}

  private val context = object : ContextWrapper(null) {
    override fun getNoBackupFilesDir() = noBackup
  }

  private fun keys() = withKeystore({ null }) {
    Keys(
      context,
      sqlite,
      // As on Android 10 and 11, where a look that fails answers as for a key that is gone.
      readKek = { entry.takeIf { keystoreAnswers } },
      makeKek = {
        if (!keystoreAnswers) throw KeyStoreException("busy")
        SecretKeySpec(Random.nextBytes(32), "AES").also { entry = it }
      },
      syncDir = {
        onSync(it)
        synced += it
      },
      log = { logged += it },
    ) {
      if (dropFails || !keystoreAnswers) throw KeyStoreException("busy")
      entry = null
    }
  }

  @Before
  fun folders() {
    noBackup.mkdirs()
    sqlite.mkdirs()
  }

  private class Step(val name: String, val breakIt: () -> Unit, val repair: () -> Unit)

  private val syncOfANewFolder =
    Step("sync of a new folder", { onSync = { if (it == noBackup) throw ErrnoException("fsync", 5) } }, { onSync = {} })

  /** The sync fails with the new file in its place; [first] runs just before. */
  private fun failSyncAfterTheMove(first: () -> Unit = {}) {
    onSync = {
      if (it == dir && file.exists()) {
        first()
        throw ErrnoException("fsync", 5)
      }
    }
  }

  private val syncAfterTheMove = Step("sync after the move", { failSyncAfterTheMove() }, { onSync = {} })

  /** As [failSyncAfterTheMove], and neither half can be dropped again. */
  private fun failSyncAndCleanUp() = failSyncAfterTheMove {
    dropFails = true
    dir.setWritable(false)
  }

  private fun repairSyncAndCleanUp() {
    onSync = {}
    dropFails = false
    dir.setWritable(true)
    synced.clear()
    logged.clear()
  }

  private fun aDatabase(name: String = "crossfog.db") = File(sqlite, name).apply { writeBytes(ByteArray(16)) }

  /** The steps before the new file is in its place that fail here without a seam; `LinkFilesTest` has the others. */
  private val beforeTheMove = listOf(
    Step("open", { temporary.mkdirs() }, { temporary.delete() }),
    // A file that is there can still be written, and not moved.
    Step("move", { dir.mkdirs(); temporary.createNewFile(); dir.setWritable(false) }, { dir.setWritable(true) }),
  )

  private fun assertKept(key: ByteArray) {
    assertEquals(KeyState.EXISTING, keys().keyState())
    assertArrayEquals(key, keys().databaseKey())
  }

  @Test
  fun aKeyIsHandedOutOnceItsFileIsInPlaceAndBothFoldersAreSynced() {
    val inPlace = mutableListOf<Pair<File, Boolean>>()
    onSync = { inPlace += it to file.exists() }
    val key = keys().databaseKey()
    assertTrue(inPlace.toString(), inPlace.containsAll(listOf(noBackup to true, dir to true)))
    assertKept(key)
  }

  @Test
  fun aFirstKeyWhoseWriteFailsIsNoKeyAndTheNextOneIsKept() {
    assumeFalse("root writes to any folder", System.getProperty("user.name") == "root")
    val steps = listOf(
      Step("folder", { dir.writeBytes(ByteArray(1)) }, { dir.delete() }),
      syncOfANewFolder,
      syncAfterTheMove,
    ) + beforeTheMove
    for (step in steps) {
      step.breakIt()
      assertThrows(step.name, IOException::class.java) { keys().databaseKey() }
      assertNull("${step.name}: no Keystore key without a file", entry)
      assertFalse(step.name, file.exists())
      assertEquals(step.name, KeyState.FRESH, keys().keyPresence())
      assertEquals(step.name, KeyState.FRESH, keys().keyState())
      step.repair()
      assertKept(keys().databaseKey())
      dir.deleteRecursively()
      entry = null
    }
  }

  @Test
  fun aFailedSyncThatLeavesOneHalfReadsAsLostAndCanBeReset() {
    assumeFalse("root deletes from any folder", System.getProperty("user.name") == "root")
    val halves = mapOf<String, () -> Unit>(
      "new Keystore key not dropped: KeyStoreException" to { dropFails = true },
      "new key file not dropped" to { dir.setWritable(false) },
    )
    for ((line, stay) in halves) {
      failSyncAfterTheMove(stay)
      assertThrows(line, IOException::class.java) { keys().databaseKey() }
      assertEquals(listOf(line), logged)
      assertEquals(line, KeyState.LOST, keys().keyState())
      assertThrows(line, KeyLostException::class.java) { keys().databaseKey() }
      repairSyncAndCleanUp()
      keys().resetKeys()
      assertKept(keys().databaseKey())
      keys().run {
        entry = null
        resetKeys()
      }
    }
  }

  @Test
  fun aKeystoreKeyThatCannotBeDroppedDoesNotHideWhyTheWriteFailed() {
    dropFails = true
    val sync = ErrnoException("fsync", 5)
    onSync = { throw sync }
    val failure = assertThrows(IOException::class.java) { keys().databaseKey() }
    assertSame(sync, failure.cause)
    assertTrue(failure.suppressed.single() is KeyStoreException)
  }

  @Test
  fun aSyncErrorOutlivesACleanUpThatDropsNeitherHalf() {
    assumeFalse("root deletes from any folder", System.getProperty("user.name") == "root")
    val sync = ErrnoException("fsync", 5)
    onSync = {
      if (it == dir && file.exists()) {
        dropFails = true
        dir.setWritable(false)
        throw sync
      }
    }
    val failure = assertThrows(IOException::class.java) { keys().databaseKey() }
    dir.setWritable(true)
    assertSame(sync, failure.cause)
    assertTrue(failure.suppressed.single() is KeyStoreException)
    assertEquals(listOf("new Keystore key not dropped: KeyStoreException", "new key file not dropped"), logged)
  }

  @Test
  fun aFailedSyncWithNoDatabaseIsLoggedAndGoesOut() {
    keys().databaseKey()
    onSync = { throw ErrnoException("fsync", 5) }
    assertThrows(IOException::class.java) { keys().databaseKey() }
    assertEquals(listOf("key folder not synced: ErrnoException"), logged)
  }

  @Test
  fun aKeyFileThatCannotBeLookedUpIsAFailureAndNothingIsReplaced() {
    keys().databaseKey()
    val bytes = file.readBytes()
    val kek = entry
    val calls = mapOf<String, () -> Unit>(
      "keyPresence" to { keys().keyPresence() },
      "keyState" to { keys().keyState() },
      "databaseKey" to { keys().databaseKey() },
      "resetKeys" to { keys().resetKeys() },
      "replaceLostDatabaseKey" to { keys().replaceLostDatabaseKey(replacement.copyOf()) },
    )
    whileNotSearchable(dir) {
      for ((name, call) in calls) assertThrows(name, IOException::class.java) { call() }
    }
    assertSame(kek, entry)
    assertArrayEquals(bytes, file.readBytes())
  }

  @Test
  fun aDatabaseThatCannotBeLookedUpKeepsItsKeyFromBeingReset() {
    val old = aLostKey()
    aDatabase()
    whileNotSearchable(sqlite) { assertThrows(IOException::class.java) { keys().resetKeys() } }
    assertArrayEquals(old, file.readBytes())
  }

  @Test
  fun aSealedFolderThatCannotBeListedMakesNoStagingKey() {
    assumeFalse("root lists any folder", System.getProperty("user.name") == "root")
    val sealed = tmp.newFolder("staging")
    check(sealed.setReadable(false))
    try {
      assertThrows(IOException::class.java) { keys().stagingKey(listOf(sealed)) }
    } finally {
      sealed.setReadable(true)
    }
  }

  @Test
  fun aKeyFileThatWasNotSyncedAndCouldNotBeDroppedIsSyncedBeforeADatabaseIsMadeWithIt() {
    assumeFalse("root deletes from any folder", System.getProperty("user.name") == "root")
    failSyncAndCleanUp()
    assertThrows(IOException::class.java) { keys().databaseKey() }
    assertEquals("both halves are still there", KeyState.EXISTING, keys().keyState())
    assertThrows(IOException::class.java) { keys().databaseKey() }
    repairSyncAndCleanUp()
    val key = keys().databaseKey()
    assertEquals(setOf(noBackup, dir), synced.toSet())
    assertKept(key)
  }

  @Test
  fun aDatabaseThatIsThereOpensAlsoWhenItsKeyFoldersCannotBeSynced() {
    for (name in listOf("crossfog.db", "crossfog.replaced.db")) {
      val key = keys().databaseKey()
      val database = aDatabase(name)
      synced.clear()
      assertArrayEquals(name, key, keys().databaseKey())
      assertEquals(name, setOf(noBackup, dir), synced.toSet())
      onSync = { throw ErrnoException("fsync", 5) }
      assertArrayEquals(name, key, keys().databaseKey())
      assertEquals("the class alone", listOf("key folder not synced: ErrnoException"), logged)
      repairSyncAndCleanUp()
      database.delete()
    }
  }

  @Test
  fun aReplacementThatWasNotSyncedAndCouldNotBeDroppedIsSyncedWhenTheNextRestoreTakesIt() {
    assumeFalse("root deletes from any folder", System.getProperty("user.name") == "root")
    aLostKey()
    aDatabase()
    failSyncAndCleanUp()
    assertThrows(IOException::class.java) { keys().replaceLostDatabaseKey(replacement.copyOf()) }
    assertEquals("both halves are still there", KeyState.EXISTING, keys().keyState())
    repairSyncAndCleanUp()
    assertArrayEquals(replacement, keys().databaseKey())
    assertEquals(setOf(noBackup, dir), synced.toSet())
  }

  /** On the JVM a call of Android's own shows as a call of the SDK stub. */
  @Test
  fun byDefaultTheFoldersAreSyncedAndAFailureIsLogged() {
    val keys = withKeystore({ null }) {
      Keys(context, sqlite, readKek = { entry }, makeKek = { SecretKeySpec(ByteArray(32), "AES") })
    }
    fun stub() = assertThrows(RuntimeException::class.java) { keys.databaseKey() }.message!!
    assertTrue(stub().contains("android.system.Os "))
    keys().databaseKey()
    aDatabase()
    assertTrue(stub().contains("android.util.Log "))
  }

  /** The bytes of a key file that nothing opens any more. */
  private fun aLostKey(): ByteArray {
    keys().databaseKey()
    entry = null
    return file.readBytes()
  }

  @Test
  fun aReplacementWhoseWriteFailsLeavesTheOldFileAndCanBeTriedAgain() {
    assumeFalse("root writes to any folder", System.getProperty("user.name") == "root")
    for (step in beforeTheMove) {
      val old = aLostKey()
      step.breakIt()
      assertThrows(step.name, IOException::class.java) { keys().replaceLostDatabaseKey(replacement.copyOf()) }
      assertNull(step.name, entry)
      assertArrayEquals(step.name, old, file.readBytes())
      assertEquals(step.name, KeyState.LOST, keys().keyState())
      step.repair()
      keys().replaceLostDatabaseKey(replacement.copyOf())
      assertKept(replacement)
      dir.deleteRecursively()
      entry = null
    }
  }

  @Test
  fun aReplacementWhoseKeystoreKeyStaysBesideTheOldFileIsNoKey() {
    aLostKey()
    dropFails = true
    temporary.mkdirs()
    assertThrows(IOException::class.java) { keys().replaceLostDatabaseKey(replacement.copyOf()) }
    assertEquals(KeyState.UNREADABLE, keys().keyState())
  }

  @Test
  fun aReplacementWhoseFolderIsNotSyncedIsNoKeyAndTheNextRestoreGetsANewOne() {
    aLostKey()
    aDatabase()
    syncAfterTheMove.breakIt()
    assertThrows(IOException::class.java) { keys().replaceLostDatabaseKey(replacement.copyOf()) }
    assertNull(entry)
    assertFalse(file.exists())
    assertEquals(KeyState.FRESH, keys().keyState())
    syncAfterTheMove.repair()
    assertKept(keys().databaseKey())
  }

  /**
   * The Keystore here cannot be reached at all, so that nothing in it is deleted either. One that answers and fails only
   * to make the new key has lost the old one: Android 10 and 11 delete it before they make another.
   */
  @Test
  fun aKeyThatOnlySeemedLostIsStillThereWhenNoNewOneCouldBeMade() {
    val key = keys().databaseKey()
    keystoreAnswers = false
    assertEquals(KeyState.LOST, keys().keyState())
    assertThrows(KeyStoreException::class.java) { keys().replaceLostDatabaseKey(replacement.copyOf()) }
    keystoreAnswers = true
    assertKept(key)
  }

  @Test
  fun leftoversOfAWriteAreNoKeyAndAResetDropsThem() {
    dir.mkdirs()
    val leftovers = listOf(temporary, File(dir, "${StoredNames.DATABASE_KEY_FILE}.new"))
    for (leftover in leftovers) leftover.writeBytes(ByteArray(100))
    assertEquals(KeyState.FRESH, keys().keyState())
    assertKept(keys().databaseKey())
    for (leftover in leftovers) leftover.writeBytes(ByteArray(100))
    entry = null
    keys().resetKeys()
    assertEquals(emptyList<String>(), dir.list()!!.toList())
  }
}

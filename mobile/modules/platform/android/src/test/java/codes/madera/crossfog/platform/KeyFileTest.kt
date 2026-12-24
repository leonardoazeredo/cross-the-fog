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
  private var onSync: (File) -> Unit = {}

  private fun keys() = withKeystore({ null }) {
    Keys(
      object : ContextWrapper(null) {
        override fun getNoBackupFilesDir() = noBackup
      },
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

  private fun syncOf(folder: File) = Step(
    "sync of ${folder.name}",
    { onSync = { if (it == folder) throw ErrnoException("fsync", 5) } },
    { onSync = {} },
  )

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
      syncOf(noBackup),
      syncOf(dir),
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
      "the Keystore key stays" to { dropFails = true },
      "the file stays" to { dir.setWritable(false) },
    )
    for ((name, stay) in halves) {
      onSync = {
        if (it == dir && file.exists()) {
          stay()
          throw IOException("sync")
        }
      }
      val failure = assertThrows(name, IOException::class.java) { keys().databaseKey() }
      assertEquals(name, "sync", failure.message)
      assertEquals(name, KeyState.LOST, keys().keyState())
      assertThrows(name, KeyLostException::class.java) { keys().databaseKey() }
      onSync = {}
      dropFails = false
      dir.setWritable(true)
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
    val sync = IOException("sync")
    onSync = { throw sync }
    val failure = assertThrows(IOException::class.java) { keys().databaseKey() }
    assertSame(sync, failure)
    assertTrue(failure.suppressed.single() is KeyStoreException)
  }

  @Test
  fun aKeyFileThatWasNotSyncedAndCouldNotBeDroppedIsSyncedBeforeADatabaseIsMadeWithIt() {
    assumeFalse("root deletes from any folder", System.getProperty("user.name") == "root")
    onSync = {
      if (it == dir && file.exists()) {
        dropFails = true
        dir.setWritable(false)
        throw IOException("sync")
      }
    }
    assertThrows(IOException::class.java) { keys().databaseKey() }
    assertEquals("both halves are still there", KeyState.EXISTING, keys().keyState())
    assertThrows(IOException::class.java) { keys().databaseKey() }
    dir.setWritable(true)
    onSync = {}
    synced.clear()
    val key = keys().databaseKey()
    assertEquals(setOf(noBackup, dir), synced.toSet())
    assertKept(key)
  }

  @Test
  fun aDatabaseThatIsThereOpensAlsoWhenNoFolderCanBeSynced() {
    for (name in listOf("crossfog.db", "crossfog.replaced.db")) {
      val key = keys().databaseKey()
      val database = File(sqlite, name).apply { writeBytes(ByteArray(16)) }
      onSync = { throw IOException("sync") }
      assertArrayEquals(name, key, keys().databaseKey())
      onSync = {}
      database.delete()
    }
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
  fun aReplacementWhoseFolderIsNotSyncedIsNoKey() {
    aLostKey()
    syncOf(dir).breakIt()
    assertThrows(IOException::class.java) { keys().replaceLostDatabaseKey(replacement.copyOf()) }
    assertNull(entry)
    assertFalse(file.exists())
    assertEquals(KeyState.FRESH, keys().keyState())
  }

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

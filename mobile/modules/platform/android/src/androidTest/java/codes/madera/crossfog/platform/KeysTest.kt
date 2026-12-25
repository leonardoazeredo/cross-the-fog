package codes.madera.crossfog.platform

import android.content.Context
import android.security.keystore.KeyProperties
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.io.IOException
import java.security.KeyStore
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class KeysTest {
  private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
  private val sqliteDir = File(context.cacheDir, "keys-test-sqlite")

  private fun keys() = Keys(context, sqliteDir)

  private fun aliasPresent() =
    KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.containsAlias(Keys.KEK_ALIAS)

  @Before
  fun start() = reset()

  @After
  fun finish() = reset()

  @Test
  fun firstCallCreatesTheFileAndReturnsThirtyTwoBytes() {
    val keys = Keys(context)
    assertEquals(KeyState.FRESH, keys.keyState())
    val key = keys.databaseKey()
    assertEquals(32, key.size)
    assertTrue(keys.databaseKeyFile.exists())
    assertEquals(KeyState.EXISTING, keys.keyState())
  }

  @Test
  fun theFileLivesUnderNoBackupFilesDir() {
    val keys = Keys(context)
    keys.databaseKey()
    assertTrue(keys.databaseKeyFile.path.startsWith(context.noBackupFilesDir.path))
  }

  @Test
  fun aSecondInstanceReturnsTheSameBytes() {
    val first = Keys(context).databaseKey()
    assertArrayEquals(first, Keys(context).databaseKey())
  }

  @Test
  fun theKeyOnDiskIsNotTheKey() {
    val keys = Keys(context)
    val key = keys.databaseKey()
    assertFalse(keys.databaseKeyFile.readBytes().contentEquals(key))
  }

  @Test
  fun deletingTheFileWithTheAliasPresentIsALostKey() {
    val keys = Keys(context)
    keys.databaseKey()
    assertTrue(keys.databaseKeyFile.delete())
    assertEquals(KeyState.LOST, keys.keyState())
    assertThrows(KeyLostException::class.java) { keys.databaseKey() }
  }

  @Test
  fun aFileWithoutTheKeystoreKeyIsALostKey() {
    val keys = Keys(context)
    keys.databaseKey()
    KeyStore.getInstance("AndroidKeyStore").apply {
      load(null)
      deleteEntry(Keys.KEK_ALIAS)
    }
    assertEquals(KeyState.LOST, keys.keyState())
    assertThrows(KeyLostException::class.java) { keys.databaseKey() }
  }

  @Test
  fun aDamagedFileFailsTheReadAndIsUnreadable() {
    val keys = Keys(context)
    keys.databaseKey()
    keys.databaseKeyFile.writeBytes(ByteArray(60))
    assertThrows(KeyLostException::class.java) { Keys(context).databaseKey() }
    assertEquals(KeyState.UNREADABLE, Keys(context).keyState())
  }

  @Test
  fun aFileThatDoesNotMatchTheKeystoreKeyIsUnreadable() {
    val keys = Keys(context)
    keys.databaseKey()
    keys.databaseKeyFile.writeBytes(ByteArray(60))
    assertEquals(KeyState.UNREADABLE, Keys(context).keyState())
  }

  @Test
  fun anAliasWithOnlyAStrayNewFileIsALostKey() {
    val keys = keys()
    keys.databaseKey()
    val stray = File(keys.databaseKeyFile.path + ".new")
    assertTrue(keys.databaseKeyFile.renameTo(stray))
    assertEquals(KeyState.LOST, keys.keyState())
    assertThrows(KeyLostException::class.java) { keys.databaseKey() }
  }

  @Test
  fun resetWithNoDatabaseRecoversAKillBetweenTheKeystoreKeyAndTheFile() {
    val keys = keys()
    keys.databaseKey()
    val stray = File(keys.databaseKeyFile.path + ".new")
    assertTrue(keys.databaseKeyFile.renameTo(stray))
    keys.resetKeys()
    assertFalse(stray.exists())
    assertFalse(aliasPresent())
    assertEquals(KeyState.FRESH, keys.keyState())
    assertEquals(32, keys.databaseKey().size)
    assertEquals(KeyState.EXISTING, keys.keyState())
  }

  @Test
  fun resetWithNoDatabaseDropsAFileWithoutItsKeystoreKey() {
    val keys = keys()
    keys.databaseKey()
    KeyStore.getInstance("AndroidKeyStore").apply {
      load(null)
      deleteEntry(Keys.KEK_ALIAS)
    }
    keys.resetKeys()
    assertFalse(keys.databaseKeyFile.exists())
    assertEquals(KeyState.FRESH, keys.keyState())
  }

  @Test
  fun resetWithNoDatabaseDropsAnUnreadableKey() {
    val keys = keys()
    keys.databaseKey()
    keys.databaseKeyFile.writeBytes(ByteArray(60))
    keys.resetKeys()
    assertEquals(KeyState.FRESH, keys.keyState())
    assertEquals(32, keys.databaseKey().size)
  }

  @Test
  fun resetIsRefusedWhileADatabaseFileExists() {
    for (name in listOf("crossfog.db", "crossfog.replaced.db")) {
      reset()
      val keys = keys()
      keys.databaseKey()
      keys.databaseKeyFile.delete()
      File(sqliteDir, name).writeBytes(ByteArray(16))
      assertThrows(name, KeyRefusedException::class.java) { keys.resetKeys() }
      assertEquals(name, KeyState.LOST, keys.keyState())
      assertTrue(name, aliasPresent())
    }
  }

  @Test
  fun resetIsRefusedForAnUnreadableKeyWhileADatabaseFileExists() {
    for (name in listOf("crossfog.db", "crossfog.replaced.db")) {
      reset()
      val keys = keys()
      keys.databaseKey()
      keys.databaseKeyFile.writeBytes(ByteArray(60))
      File(sqliteDir, name).writeBytes(ByteArray(16))
      assertThrows(name, KeyRefusedException::class.java) { keys.resetKeys() }
      assertEquals(name, KeyState.UNREADABLE, keys.keyState())
      assertTrue(name, aliasPresent())
    }
  }

  @Test
  fun resetOnAFreshStateDropsAStrayNewFile() {
    val keys = keys()
    val stray = File(keys.databaseKeyFile.path + ".new")
    stray.parentFile!!.mkdirs()
    stray.writeBytes(ByteArray(8))
    assertEquals(KeyState.FRESH, keys.keyState())
    keys.resetKeys()
    assertFalse(stray.exists())
    assertEquals(KeyState.FRESH, keys.keyState())
  }

  @Test
  fun resetKeepsTheKeystoreFailureWhenTheEntryCannotBeDropped() {
    val busy = java.security.KeyStoreException("keystore busy")
    val keys = Keys(context, sqliteDir) { throw busy }
    keys.databaseKey()
    assertTrue(keys.databaseKeyFile.delete())
    assertEquals(KeyState.LOST, keys.keyState())
    val e = assertThrows(IllegalStateException::class.java) { keys.resetKeys() }
    assertEquals("the old database key could not be dropped", e.message)
    assertSame(busy, e.cause)
    // The failure is not a KeyRefusedException: JS reads it as an unavailable key, never as a refusal.
    assertFalse(e is KeyRefusedException)
    assertTrue(aliasPresent())
  }

  @Test
  fun resetIsRefusedForAKeyThatStillWorks() {
    val keys = keys()
    val key = keys.databaseKey()
    assertThrows(KeyRefusedException::class.java) { keys.resetKeys() }
    assertArrayEquals(key, keys.databaseKey())
  }

  @Test
  fun replacingAnUnreadableKeyKeepsTheGivenKey() {
    val keys = Keys(context)
    keys.databaseKey()
    keys.databaseKeyFile.writeBytes(ByteArray(60))
    assertEquals(KeyState.UNREADABLE, keys.keyState())
    val fresh = ByteArray(32) { (it + 1).toByte() }
    keys.replaceLostDatabaseKey(fresh.copyOf())
    assertEquals(KeyState.EXISTING, keys.keyState())
    assertArrayEquals(fresh, Keys(context).databaseKey())
  }

  @Test
  fun anEmptyOrTruncatedFileFailsTheReadAndIsUnreadable() {
    val keys = Keys(context)
    keys.databaseKey()
    for (size in listOf(0, 10)) {
      keys.databaseKeyFile.writeBytes(ByteArray(size))
      assertThrows("size $size", KeyLostException::class.java) { Keys(context).databaseKey() }
      assertEquals("size $size", KeyState.UNREADABLE, Keys(context).keyState())
    }
  }

  @Test
  fun twoInstancesRacingOnAFreshInstallAgreeOnTheKey() {
    val results = java.util.concurrent.ConcurrentLinkedQueue<ByteArray>()
    val threads = List(4) { Thread { results.add(Keys(context).databaseKey()) } }
    threads.forEach { it.start() }
    threads.forEach { it.join() }
    assertEquals(4, results.size)
    results.forEach { assertArrayEquals(results.first(), it) }
  }

  @Test
  fun theStagingKeyIsTheSameAcrossInstances() {
    val first = Keys(context).stagingKey()
    assertEquals(KeyProperties.KEY_ALGORITHM_AES, first.algorithm)
    // Keystore keys expose no material, so the check is that one instance's blob opens under the other's.
    val blob = KeyWrap(first, "id").wrap(byteArrayOf(1, 2, 3))
    assertArrayEquals(byteArrayOf(1, 2, 3), KeyWrap(Keys(context).stagingKey(), "id").unwrap(blob))
  }

  @Test
  fun aLostKeySaysWhichHalfIsMissing() {
    val keys = keys()
    keys.databaseKey()
    keys.databaseKeyFile.delete()
    assertEquals("the database key file is missing", assertThrows(KeyLostException::class.java) { keys.databaseKey() }.message)
    reset()
    keys.databaseKey()
    KeyStore.getInstance("AndroidKeyStore").apply {
      load(null)
      deleteEntry(Keys.KEK_ALIAS)
    }
    assertEquals("the Keystore key is missing", assertThrows(KeyLostException::class.java) { keys.databaseKey() }.message)
  }

  @Test
  fun replacingAFileWithoutItsKeystoreKeyKeepsTheGivenKey() {
    val keys = keys()
    keys.databaseKey()
    KeyStore.getInstance("AndroidKeyStore").apply {
      load(null)
      deleteEntry(Keys.KEK_ALIAS)
    }
    val fresh = ByteArray(32) { (it + 1).toByte() }
    keys.replaceLostDatabaseKey(fresh.copyOf())
    assertEquals(KeyState.EXISTING, keys.keyState())
    assertArrayEquals(fresh, Keys(context).databaseKey())
  }

  @Test
  fun presenceReadsWithoutUnwrappingTheKey() {
    val keys = keys()
    assertEquals(KeyState.FRESH, keys.keyPresence())
    keys.databaseKey()
    assertEquals(KeyState.EXISTING, keys.keyPresence())
    // An unreadable key still has both halves, which is why a caller reads the key and asks keyState on failure.
    keys.databaseKeyFile.writeBytes(ByteArray(60))
    assertEquals(KeyState.EXISTING, keys.keyPresence())
    assertEquals(KeyState.UNREADABLE, keys.keyState())
    assertTrue(keys.databaseKeyFile.delete())
    assertEquals(KeyState.LOST, keys.keyPresence())
  }

  @Test
  fun aFreshKeyCannotBeReplaced() {
    val keys = keys()
    assertThrows(KeyRefusedException::class.java) { keys.replaceLostDatabaseKey(ByteArray(32)) }
    assertEquals(KeyState.FRESH, keys.keyState())
  }

  @Test
  fun aFailedKeyFileWriteLeavesNoKeystoreKeyBehind() {
    val keys = keys()
    val dir = keys.databaseKeyFile.parentFile!!
    dir.deleteRecursively()
    // A file where the directory belongs, so creating it fails.
    dir.writeBytes(byteArrayOf(0))
    try {
      assertThrows(IOException::class.java) { keys.databaseKey() }
      assertFalse(aliasPresent())
      assertEquals(KeyState.FRESH, keys.keyState())
    } finally {
      dir.delete()
    }
  }

  /** What a write of the key file has before the move: this version's file, and that of the versions that wrote with AtomicFile. */
  private fun temporaryFiles() = listOf(".tmp", ".new").map { File(Keys(context).databaseKeyFile.path + it) }

  @Test
  fun aKeyFileThatCannotBeSyncedIsNotKept() {
    keys().databaseKeyFile.parentFile!!.mkdirs()
    // It takes every write, and Linux refuses to sync it.
    for (file in temporaryFiles()) Os.symlink("/dev/null", file.path)
    assertThrows(IOException::class.java) { keys().databaseKey() }
    assertFalse(aliasPresent())
    assertEquals(KeyState.FRESH, keys().keyState())
  }

  @Test
  fun aKeyFileThatCannotBeMovedIntoPlaceIsNotKept() {
    val file = keys().databaseKeyFile
    // A folder that is not empty comes in the way after the look for the file.
    val keys = Keys(context, sqliteDir, readKek = { null.also { File(file, "x").mkdirs() } })
    try {
      assertThrows(IOException::class.java) { keys.databaseKey() }
      assertFalse(aliasPresent())
    } finally {
      file.deleteRecursively()
    }
    assertEquals(KeyState.FRESH, keys().keyState())
  }

  @Test
  fun aReplacementThatCannotBeMovedIntoPlaceIsNotKept() {
    val keys = keys()
    try {
      File(keys.databaseKeyFile, "x").mkdirs()
      assertEquals(KeyState.LOST, keys.keyState())
      assertThrows(IOException::class.java) { keys.replaceLostDatabaseKey(ByteArray(32)) }
      assertFalse(aliasPresent())
    } finally {
      keys.databaseKeyFile.deleteRecursively()
    }
  }

  private fun keysWhoseFolderCannotBeSynced() =
    Keys(context, sqliteDir, syncDir = { throw ErrnoException("fsync", OsConstants.EIO) })
      // A folder that is there is not synced before the file is in its place.
      .also { it.databaseKeyFile.parentFile!!.mkdirs() }

  @Test
  fun aKeyFileWhoseFolderCannotBeSyncedIsNotKept() {
    assertThrows(IOException::class.java) { keysWhoseFolderCannotBeSynced().databaseKey() }
    assertFalse(aliasPresent())
    assertEquals(KeyState.FRESH, keys().keyState())
    val key = keys().databaseKey()
    assertArrayEquals(key, keys().databaseKey())
  }

  @Test
  fun aFailedSyncBesideADatabaseStillHandsOutTheKey() {
    val key = keys().databaseKey()
    File(sqliteDir, "crossfog.db").writeBytes(ByteArray(16))
    val logged = mutableListOf<String>()
    val keys = Keys(context, sqliteDir, syncDir = { throw ErrnoException("fsync", OsConstants.EIO) }, log = { logged += it })
    assertArrayEquals(key, keys.databaseKey())
    assertEquals(listOf("key folder not synced: ErrnoException"), logged)
  }

  @Test
  fun aKeyFileThatCannotBeLookedUpIsNotALostKey() {
    val keys = keys()
    val key = keys.databaseKey()
    val dir = keys.databaseKeyFile.parentFile!!
    assertTrue(dir.setExecutable(false))
    try {
      assertThrows(IOException::class.java) { keys.keyPresence() }
      assertThrows(IOException::class.java) { keys.resetKeys() }
    } finally {
      dir.setExecutable(true)
    }
    assertArrayEquals(key, keys.databaseKey())
  }

  @Test
  fun aReplacementThatFailsBeforeItsMoveLeavesTheOldFile() {
    keys().databaseKey()
    val old = ByteArray(60)
    keys().databaseKeyFile.writeBytes(old)
    val inTheWay = temporaryFiles().first().apply { mkdirs() }
    val fresh = ByteArray(32) { (it + 3).toByte() }
    assertThrows(IOException::class.java) { keys().replaceLostDatabaseKey(fresh.copyOf()) }
    assertArrayEquals(old, keys().databaseKeyFile.readBytes())
    assertFalse(aliasPresent())
    assertEquals(KeyState.LOST, keys().keyState())
    inTheWay.delete()
    keys().replaceLostDatabaseKey(fresh.copyOf())
    assertArrayEquals(fresh, keys().databaseKey())
  }

  @Test
  fun aReplacementWhoseFolderCannotBeSyncedIsNotKept() {
    keys().databaseKey()
    keys().databaseKeyFile.writeBytes(ByteArray(60))
    assertThrows(IOException::class.java) { keysWhoseFolderCannotBeSynced().replaceLostDatabaseKey(ByteArray(32)) }
    assertFalse(aliasPresent())
    assertEquals(KeyState.FRESH, keys().keyState())
  }

  @Test
  fun leftoversOfAWriteAreNoKeyAndDoNotStopTheNextOne() {
    keys().databaseKeyFile.parentFile!!.mkdirs()
    for (file in temporaryFiles()) file.writeBytes(ByteArray(100))
    assertEquals(KeyState.FRESH, keys().keyState())
    val key = keys().databaseKey()
    assertArrayEquals(key, keys().databaseKey())
  }

  @Test
  fun replacingALostKeyKeepsTheGivenKey() {
    val keys = Keys(context)
    val old = keys.databaseKey()
    keys.databaseKeyFile.delete()
    assertEquals(KeyState.LOST, keys.keyState())
    val fresh = ByteArray(32) { (it + 1).toByte() }
    keys.replaceLostDatabaseKey(fresh.copyOf())
    assertFalse(fresh.contentEquals(old))
    assertEquals(KeyState.EXISTING, keys.keyState())
    assertArrayEquals(fresh, Keys(context).databaseKey())
  }

  @Test
  fun aKeyThatStillWorksCannotBeReplaced() {
    val keys = Keys(context)
    val key = keys.databaseKey()
    assertThrows(KeyRefusedException::class.java) { keys.replaceLostDatabaseKey(ByteArray(32)) }
    assertArrayEquals(key, keys.databaseKey())
  }

  @Test
  fun aLostKeyIsNotReplacedWithAKeyOfTheWrongLength() {
    val keys = Keys(context)
    keys.databaseKey()
    keys.databaseKeyFile.delete()
    assertThrows(IllegalArgumentException::class.java) { keys.replaceLostDatabaseKey(ByteArray(16)) }
    assertEquals(KeyState.LOST, keys.keyState())
  }

  private fun reset() {
    Keys(context).databaseKeyFile.delete()
    temporaryFiles().forEach { it.delete() }
    sqliteDir.deleteRecursively()
    sqliteDir.mkdirs()
    KeyStore.getInstance("AndroidKeyStore").apply {
      load(null)
      listOf(Keys.KEK_ALIAS, Keys.STAGING_ALIAS).forEach { if (containsAlias(it)) deleteEntry(it) }
    }
  }

  // A Keystore read that the test controls: it fails or finds no key while `mode` says so, and reads the real
  // Keystore otherwise, so one instance can create a key and then see it fail.
  private class Reads {
    var mode: Mode = Mode.REAL
    var looks = 0
    enum class Mode { REAL, BUSY, NO_KEY, NO_KEY_ONCE }

    fun read(alias: String): javax.crypto.SecretKey? = when (mode.also { looks++ }) {
      Mode.NO_KEY_ONCE -> null.also { mode = Mode.REAL }
      Mode.BUSY -> throw java.security.UnrecoverableKeyException("keystore busy")
      Mode.NO_KEY -> null
      Mode.REAL -> KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.getKey(alias, null) as javax.crypto.SecretKey?
    }
  }

  private fun keysWith(reads: Reads) = Keys(context, sqliteDir, readKek = reads::read)

  @Test
  fun resetIsRefusedForAKeyThatReadsExistingAfterATransientFailure() {
    val reads = Reads()
    val keys = keysWith(reads)
    val key = keys.databaseKey()
    reads.mode = Reads.Mode.BUSY
    assertEquals(KeyState.EXISTING, keys.keyState())
    assertThrows(KeyRefusedException::class.java) { keys.resetKeys() }
    assertTrue(keys.databaseKeyFile.exists())
    assertTrue(aliasPresent())
    reads.mode = Reads.Mode.REAL
    assertArrayEquals(key, keys.databaseKey())
  }

  @Test
  fun replacingIsRefusedForAKeyThatReadsExistingAfterATransientFailure() {
    val reads = Reads()
    val keys = keysWith(reads)
    val key = keys.databaseKey()
    reads.mode = Reads.Mode.BUSY
    assertThrows(KeyRefusedException::class.java) {
      keys.replaceLostDatabaseKey(ByteArray(32) { (it + 1).toByte() })
    }
    assertTrue(keys.databaseKeyFile.exists())
    assertTrue(aliasPresent())
    reads.mode = Reads.Mode.REAL
    assertArrayEquals(key, keys.databaseKey())
  }

  @Test
  fun anAliasWithNoKeystoreKeyBehindItReadsLostAndAResetWithNoDatabaseSucceeds() {
    val reads = Reads()
    val keys = keysWith(reads)
    keys.databaseKey()
    reads.mode = Reads.Mode.NO_KEY
    assertEquals(KeyState.LOST, keys.keyState())
    assertThrows(KeyLostException::class.java) { keys.databaseKey() }.also {
      assertEquals(KeyLoss.ABSENT, it.loss)
    }
    reads.mode = Reads.Mode.NO_KEY
    keys.resetKeys()
    reads.mode = Reads.Mode.REAL
    assertEquals(KeyState.FRESH, keys.keyState())
    assertEquals(32, keys.databaseKey().size)
  }

  @Test
  fun anAliasWithNoKeystoreKeyBehindItMayBeReplaced() {
    val reads = Reads()
    val keys = keysWith(reads)
    keys.databaseKey()
    reads.mode = Reads.Mode.NO_KEY
    val fresh = ByteArray(32) { (it + 2).toByte() }
    keys.replaceLostDatabaseKey(fresh.copyOf())
    reads.mode = Reads.Mode.REAL
    assertEquals(KeyState.EXISTING, keys.keyState())
    assertArrayEquals(fresh, keys.databaseKey())
  }

  @Test
  fun aKeystoreThatFailsBesideTheKeyFileIsNotALostKeyAndNothingReplacesIt() {
    val reads = Reads()
    val keys = keysWith(reads)
    keys.databaseKey()
    val file = keys.databaseKeyFile.readBytes()
    // `containsAlias` says no for a Keystore that fails, so the real entry goes, and a look at it would read as lost.
    KeyStore.getInstance("AndroidKeyStore").apply {
      load(null)
      deleteEntry(Keys.KEK_ALIAS)
    }
    reads.mode = Reads.Mode.BUSY
    assertEquals(KeyState.EXISTING, keys.keyPresence())
    assertEquals(KeyState.EXISTING, keys.keyState())
    assertEquals(KeyLoss.MAY_RECOVER, assertThrows(KeyLostException::class.java) { keys.databaseKey() }.loss)
    assertThrows(KeyRefusedException::class.java) { keys.resetKeys() }
    assertThrows(KeyRefusedException::class.java) { keys.replaceLostDatabaseKey(ByteArray(32)) }
    assertArrayEquals(file, keys.databaseKeyFile.readBytes())
    assertFalse("no new key", aliasPresent())
  }

  @Test
  fun aKeystoreThatFailsWithNoKeyFileGivesNoStateAndMakesNoKey() {
    val reads = Reads().apply { mode = Reads.Mode.BUSY }
    val keys = keysWith(reads)
    val calls = mapOf<String, () -> Unit>(
      "keyPresence" to { keys.keyPresence() },
      "keyState" to { keys.keyState() },
      "databaseKey" to { keys.databaseKey() },
      "resetKeys" to { keys.resetKeys() },
      "replaceLostDatabaseKey" to { keys.replaceLostDatabaseKey(ByteArray(32)) },
    )
    for ((name, call) in calls) assertThrows(name, java.security.UnrecoverableKeyException::class.java) { call() }
    assertFalse(aliasPresent())
    reads.mode = Reads.Mode.REAL
    assertEquals(KeyState.FRESH, keys.keyState())
  }

  @Test
  fun aResetWhoseLastLookFailsKeepsTheFailureToDropTheEntry() {
    val reads = Reads()
    val drop = java.security.KeyStoreException("cannot drop")
    val keys = Keys(context, sqliteDir, readKek = reads::read) {
      reads.mode = Reads.Mode.BUSY
      throw drop
    }
    keys.databaseKey()
    reads.mode = Reads.Mode.NO_KEY
    val e = assertThrows(java.security.UnrecoverableKeyException::class.java) { keys.resetKeys() }
    assertSame(drop, e.suppressed.single())
  }

  private fun sealedUnder(key: javax.crypto.SecretKey) = KeyWrap(key, "id").wrap(byteArrayOf(1, 2, 3))

  private fun opens(keys: Keys, blob: ByteArray) =
    runCatching { KeyWrap(keys.stagingKey(), "id").unwrap(blob) }.getOrNull()?.contentEquals(byteArrayOf(1, 2, 3)) ?: false

  @Test
  fun aStagingKeyMissedOnceIsKeptWhileASealedFileWaits() {
    val reads = Reads()
    val keys = keysWith(reads)
    val blob = sealedUnder(keys.stagingKey())
    File(sqliteDir, "waiting.bin").writeBytes(blob)
    reads.mode = Reads.Mode.NO_KEY_ONCE
    reads.looks = 0
    keys.stagingKey(listOf(sqliteDir))
    assertEquals(2, reads.looks)
    assertTrue(opens(keys, blob))
  }

  /** Whether [block] sleeps on this thread, with no clock: a sleep of an interrupted thread throws at once. */
  private fun sleeps(block: () -> Unit): Boolean {
    Thread.currentThread().interrupt()
    return try {
      block()
      false
    } catch (e: InterruptedException) {
      true
    } finally {
      Thread.interrupted()
    }
  }

  @Test
  fun offTheMainThreadAPauseComesBeforeTheSecondLook() {
    val reads = Reads()
    val keys = keysWith(reads)
    val blob = sealedUnder(keys.stagingKey())
    File(sqliteDir, "waiting.bin").writeBytes(blob)
    reads.mode = Reads.Mode.NO_KEY_ONCE
    reads.looks = 0
    assertTrue(sleeps { keys.stagingKey(listOf(sqliteDir)) })
    assertEquals(1, reads.looks)
    assertTrue("a pause that is cut short makes no key", opens(keys, blob))
  }

  @Test
  fun onTheMainThreadTheSecondLookComesWithoutAPause() {
    val reads = Reads()
    val keys = keysWith(reads)
    val blob = sealedUnder(keys.stagingKey())
    File(sqliteDir, "waiting.bin").writeBytes(blob)
    reads.mode = Reads.Mode.NO_KEY_ONCE
    reads.looks = 0
    var slept = true
    InstrumentationRegistry.getInstrumentation().runOnMainSync { slept = sleeps { keys.stagingKey(listOf(sqliteDir)) } }
    assertFalse(slept)
    assertEquals(2, reads.looks)
    assertTrue(opens(keys, blob))
  }

  @Test
  fun aStagingKeyMissedTwiceIsMadeAnew() {
    val reads = Reads()
    val keys = keysWith(reads)
    val blob = sealedUnder(keys.stagingKey())
    File(sqliteDir, "waiting.bin").writeBytes(blob)
    reads.mode = Reads.Mode.NO_KEY
    reads.looks = 0
    keys.stagingKey(listOf(sqliteDir))
    assertEquals(2, reads.looks)
    reads.mode = Reads.Mode.REAL
    assertFalse(opens(keys, blob))
  }

  @Test
  fun withNoSealedFileTheFirstLookForTheStagingKeyDecides() {
    val reads = Reads()
    val keys = keysWith(reads)
    keys.stagingKey(listOf(sqliteDir))
    assertEquals(1, reads.looks)
    assertTrue(opens(keys, sealedUnder(keys.stagingKey())))
  }

  @Test
  fun aKeystoreThatFailsMakesNoStagingKey() {
    val reads = Reads()
    val keys = keysWith(reads)
    val blob = sealedUnder(keys.stagingKey())
    File(sqliteDir, "waiting.bin").writeBytes(blob)
    reads.mode = Reads.Mode.BUSY
    assertThrows(java.security.UnrecoverableKeyException::class.java) { keys.stagingKey(listOf(sqliteDir)) }
    reads.mode = Reads.Mode.REAL
    assertTrue(opens(keys, blob))
  }
}

package codes.madera.crossfog.platform

import android.system.ErrnoException
import codes.madera.crossfog.link.ItemKind
import codes.madera.crossfog.link.ItemLedger
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeFalse
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Runs [block] while nothing in [folder] can be looked up. */
internal fun whileNotSearchable(folder: File, block: () -> Unit) {
  assumeFalse("root searches any folder", System.getProperty("user.name") == "root")
  check(folder.setExecutable(false))
  try {
    block()
  } finally {
    folder.setExecutable(true)
  }
}

class LinkFilesTest {
  @get:Rule val tmp = TemporaryFolder()

  private val dir get() = File(tmp.root, "link")
  private val pin = ByteArray(32) { (it + 1).toByte() }

  private val old = ByteArray(40) { 1 }
  private val new = ByteArray(60) { 2 }

  /** What `file` holds after a write of [new] over [old] that fails with a [failure], and whether the write said that it was moved. */
  private fun afterAFailedWrite(
    syncDir: (File) -> Unit = {},
    open: (File) -> FileOutputStream = ::FileOutputStream,
    failure: Class<out Exception> = IOException::class.java,
  ): Pair<ByteArray, Boolean> {
    writeFileAtomically(dir, "file", old, {})
    var moved = false
    assertThrows(failure) { writeFileAtomically(dir, "file", new, syncDir, open) { moved = true } }
    return File(dir, "file").readBytes() to moved
  }

  private fun assertOld(name: String, after: Pair<ByteArray, Boolean>) {
    assertArrayEquals(name, old, after.first)
    assertFalse(name, after.second)
  }

  @Test
  fun aWriteThatFailsBeforeTheMoveThrowsAndLeavesTheOldFile() {
    assertOld("open", afterAFailedWrite(open = { throw IOException("open") }))
    assertOld("write", afterAFailedWrite(open = {
      object : FileOutputStream(it) {
        override fun write(b: ByteArray) = throw IOException("write")
      }
    }))
    assertOld("sync", afterAFailedWrite(open = {
      object : FileOutputStream(it) {
        // A file that is closed can no longer be synced.
        override fun write(b: ByteArray) = super.write(b).also { close() }
      }
    }))
    assertOld("close", afterAFailedWrite(open = {
      object : FileOutputStream(it) {
        override fun close() {
          super.close()
          throw IOException("close")
        }
      }
    }))
    assertOld("move", afterAFailedWrite(open = {
      object : FileOutputStream(it) {
        override fun close() {
          super.close()
          it.delete()
        }
      }
    }))
  }

  @Test
  fun aWriteWhoseFolderCannotBeSyncedThrowsWithTheNewFileInPlace() {
    val (bytes, moved) = afterAFailedWrite(syncDir = { throw ErrnoException("fsync", 5) }, failure = ErrnoException::class.java)
    assertArrayEquals(new, bytes)
    assertTrue(moved)
  }

  @Test
  fun aPinThatCannotBeReadIsNotNoPin() {
    // A folder in its place is there and gives no bytes, whoever runs the test.
    File(dir, StoredNames.LINK_PIN_FILE).mkdirs()
    assertThrows(IOException::class.java) { FilePinStore(dir, {}).get() }
  }

  @Test
  fun aPinThatCannotBeLookedUpIsNotNoPin() {
    val store = FilePinStore(dir, {})
    store.put(pin)
    whileNotSearchable(dir) { assertThrows(IOException::class.java) { store.get() } }
    assertArrayEquals(pin, store.get())
  }

  @Test
  fun aPinReadsBackAfterItWasPut() {
    val store = FilePinStore(dir, {})
    assertNull(store.get())
    store.put(pin)
    assertArrayEquals(pin, FilePinStore(dir, {}).get())
  }

  @Test
  fun aSecondPutReplacesTheFirst() {
    val store = FilePinStore(dir, {})
    store.put(pin)
    store.put(ByteArray(32) { 9 })
    assertArrayEquals(ByteArray(32) { 9 }, store.get())
  }

  @Test
  fun clearRemovesThePinAndClearingTwiceIsFine() {
    val store = FilePinStore(dir, {})
    store.put(pin)
    store.clear()
    assertNull(store.get())
    store.clear()
  }

  @Test
  fun clearingAfterAWriteSyncsTheDirectory() {
    val synced = mutableListOf<File>()
    val store = FilePinStore(dir, { synced += it })
    store.put(pin)
    synced.clear()
    store.clear()
    assertEquals(listOf(dir), synced)
  }

  @Test
  fun clearingWhenNothingWasEverWrittenNeedsNoDirectory() {
    // a directory sync on a directory that does not exist throws, as the real one does
    val strict = { d: File -> if (!d.isDirectory) throw IOException("no such directory") }
    FilePinStore(dir, strict).clear()
    assertNull(FilePinStore(dir, strict).get())
  }

  @Test
  fun aPinOfTheWrongSizeIsRefused() {
    val store = FilePinStore(dir, {})
    assertThrows(IllegalArgumentException::class.java) { store.put(ByteArray(31)) }
    assertThrows(IllegalArgumentException::class.java) { store.put(ByteArray(33)) }
    assertNull(store.get())
  }

  @Test
  fun aDamagedPinFileReadsAsNoPin() {
    FilePinStore(dir, {}).put(pin)
    File(dir, StoredNames.LINK_PIN_FILE).writeBytes(ByteArray(5))
    assertNull(FilePinStore(dir, {}).get())
  }

  @Test
  fun theCallerSeesTheStoredCopyNotTheCallersArray() {
    val store = FilePinStore(dir, {})
    val given = pin.copyOf()
    store.put(given)
    given.fill(0)
    assertArrayEquals(pin, store.get())
    store.get()!!.fill(0)
    assertArrayEquals(pin, store.get())
  }

  @Test
  fun aPutThatFailsBeforeTheRenameLeavesTheOldPinExactly() {
    val store = FilePinStore(dir, {})
    store.put(pin)
    // the temporary file cannot be created, so the write fails before anything replaces the pin
    File(dir, "${StoredNames.LINK_PIN_FILE}.tmp").mkdir()
    assertThrows(IOException::class.java) { store.put(ByteArray(32) { 9 }) }
    assertArrayEquals(pin, FilePinStore(dir, {}).get())
  }

  @Test
  fun aPutWhoseDirectorySyncFailsStillNeverReadsAHalfWrittenPin() {
    val store = FilePinStore(dir, {})
    store.put(pin)
    val failing = FilePinStore(dir, { throw ErrnoException("fsync", 5) })
    assertThrows(ErrnoException::class.java) { failing.put(ByteArray(32) { 9 }) }
    val read = FilePinStore(dir, {}).get()
    assertTrue(read != null && (read.contentEquals(pin) || read.contentEquals(ByteArray(32) { 9 })))
  }

  @Test
  fun thePinFileSitsInTheLinkDirectoryUnderItsPinnedName() {
    FilePinStore(dir, {}).put(pin)
    assertTrue(File(dir, "pin.v1").isFile)
  }

  @Test
  fun aLedgerTextReadsBackAndALaterOneReplacesIt() {
    val store = FileLedgerStore(dir, {})
    assertNull(store.read())
    store.write("ledger1 0\n")
    store.write("ledger1 1\n")
    assertEquals("ledger1 1\n", FileLedgerStore(dir, {}).read())
  }

  @Test
  fun aLedgerOverTheFileSurvivesARestart() {
    val id = "11111111-1111-4111-8111-111111111111"
    val first = ItemLedger(FileLedgerStore(dir, {}), ItemKind.ROUTE)
    repeat(3) {
      first.onClosed(
        codes.madera.crossfog.link.CloseInfo(
          codes.madera.crossfog.link.CloseReason.TIMEOUT,
          null,
          codes.madera.crossfog.link.ItemRef(ItemKind.ROUTE, id),
        ),
      )
    }
    val other = "11111111-1111-4111-8111-111111111112"
    assertEquals(other, ItemLedger(FileLedgerStore(dir, {}), ItemKind.ROUTE).prefer(listOf(id, other)))
  }

  @Test
  fun theLedgerFileKeepsItsName() {
    FileLedgerStore(dir, {}).write("ledger1 0\n")
    assertTrue(File(dir, "ledger.v1").isFile)
  }

  @Test
  fun theLinkDirectoryIsSyncedAfterEveryWriteNotOnlyTheFirst() {
    val synced = mutableListOf<File>()
    val store = FilePinStore(dir, { synced += it })
    store.put(pin)
    synced.clear()
    store.put(ByteArray(32) { 9 })
    assertEquals(listOf(tmp.root, dir), synced)
  }

  @Test
  fun aParentSyncThatFailedIsMadeAgainBeforeALaterWriteEndsWell() {
    var fails = true
    val synced = mutableListOf<File>()
    val store = FilePinStore(dir) {
      if (fails && it == tmp.root) throw ErrnoException("fsync", 5)
      synced += it
    }
    assertThrows(ErrnoException::class.java) { store.put(pin) }
    // The folder is there now.
    assertThrows(ErrnoException::class.java) { store.put(pin) }
    fails = false
    store.put(pin)
    assertTrue(tmp.root in synced)
  }

  private val first = "11111111-1111-4111-8111-111111111111"
  private val second = "11111111-1111-4111-8111-111111111112"

  @Test
  fun setAsideCountsReadBackInANewInstanceAndZeroDropsTheEntry() {
    val counts = SetAsideCounts(dir, {})
    counts.set(first, 2)
    counts.set(second, 3)
    counts.set(first, 0)
    val again = SetAsideCounts(dir, {})
    assertEquals(0, again.of(first))
    assertEquals(3, again.of(second))
    assertEquals("set-aside1\n$second 3\n", File(dir, "set-aside.v1").readText())
  }

  @Test
  fun setAsideCountsOfRoutesNoLongerQueuedArePruned() {
    val counts = SetAsideCounts(dir, {})
    counts.set(first, 1)
    counts.set(second, 1)
    counts.keepOnly(listOf(second))
    assertEquals(0, SetAsideCounts(dir, {}).of(first))
    assertEquals(1, SetAsideCounts(dir, {}).of(second))
  }

  @Test
  fun aMalformedSetAsideFileReadsAsEmpty() {
    dir.mkdirs()
    val good = "$first 2"
    for (text in listOf("", "set-aside2\n$good\n", "set-aside1\n$good\nx 1\n", "set-aside1\n$good\n$second\n", "set-aside1\n$good\n$second -1\n", "set-aside1\n$good\n$second 1 1\n")) {
      File(dir, "set-aside.v1").writeText(text)
      assertEquals(text, 0, SetAsideCounts(dir, {}).of(first))
    }
  }

  @Test
  fun aSetAsideCountWriteThatFailedIsMadeAgainByTheNextPrune() {
    val block = File(dir, "set-aside.v1.tmp")
    block.mkdirs()
    val counts = SetAsideCounts(dir, {})
    counts.set(first, 2)
    block.delete()
    counts.keepOnly(listOf(first))
    assertEquals(2, SetAsideCounts(dir, {}).of(first))
  }

  @Test
  fun aCountThatMayHaveReachedTheFileIsStillClearedFromIt() {
    dir.mkdirs()
    var syncFails = true
    val counts = SetAsideCounts(dir) { if (syncFails) throw ErrnoException("fsync", 5) }
    // written and renamed, then the directory sync fails
    counts.set(first, 2)
    val block = File(dir, "set-aside.v1.tmp")
    block.mkdirs()
    counts.set(first, 0)
    assertThrows(IOException::class.java) { counts.clear(first) }
    block.delete()
    syncFails = false
    counts.clear(first)
    assertEquals(0, SetAsideCounts(dir, {}).of(first))
  }

  @Test
  fun setAsideCountsThatCannotBeWrittenAreKeptInMemory() {
    val counts = SetAsideCounts(dir, { throw ErrnoException("fsync", 5) })
    counts.set(first, 3)
    assertEquals(3, counts.of(first))
  }

  @Test
  fun clearingAPinThatCannotBeLookedUpThrows() {
    val store = FilePinStore(dir, {})
    store.put(pin)
    whileNotSearchable(dir) { assertThrows(IOException::class.java) { store.clear() } }
    assertArrayEquals(pin, store.get())
  }

  @Test
  fun clearingAPinWhoseFolderCannotBeLookedUpThrows() {
    val parent = File(tmp.root, "parent")
    val store = FilePinStore(File(parent, "link"), {})
    store.put(pin)
    whileNotSearchable(parent) { assertThrows(IOException::class.java) { store.clear() } }
    assertArrayEquals(pin, store.get())
  }

  @Test
  fun aCountThatCouldNotBeLookedUpIsStillClearedFromTheFile() {
    SetAsideCounts(dir, {}).set(first, 3)
    val counts = SetAsideCounts(dir, {})
    whileNotSearchable(dir) { assertEquals(0, counts.of(first)) }
    assertEquals(0, counts.clear(first))
    assertEquals(0, SetAsideCounts(dir, {}).of(first))
  }
}

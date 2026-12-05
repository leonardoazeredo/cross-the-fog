package codes.madera.crossfog.platform

import java.io.File
import java.nio.ByteBuffer
import java.util.Random
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DatabaseHeaderTest {
  @get:Rule val folder = TemporaryFolder()

  // The key of the fixture, written by SQLCipher itself with this raw key: made-up rows, no real data.
  private val key = ByteArray(32) { 0xa1.toByte() }
  private val fixture = checkNotNull(javaClass.getResourceAsStream("/sqlcipher-small.db")).readBytes()

  // A page 1 laid out as SQLCipher 4 does: salt, the encrypted header block, the IV in the reserve.
  private fun firstPage(pages: Int, pageSize: Int = 4096, reserve: Int = 80, withKey: ByteArray = key, write: Int = 1, read: Int = 1): ByteArray {
    val page = ByteArray(4096).also { Random(7).nextBytes(it) }
    val header = ByteBuffer.allocate(16)
    header.putShort(0, pageSize.toShort())
    header.put(2, write.toByte()).put(3, read.toByte()).put(4, reserve.toByte()).put(5, 64).put(6, 32).put(7, 32)
    header.putInt(12, pages)
    val cipher = Cipher.getInstance("AES/CBC/NoPadding")
    cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(withKey, "AES"), IvParameterSpec(page, 4096 - 80, 16))
    cipher.doFinal(header.array()).copyInto(page, 16)
    return page
  }

  private fun fileOf(bytes: ByteArray): File = folder.newFile().also { it.writeBytes(bytes) }

  @Test
  fun readsThePageCountFromAFileSqlcipherWrote() {
    assertEquals(12, fixture.size / 4096)
    assertEquals(12L, DatabaseHeader.pages(fixture.copyOf(4096), key))
  }

  @Test
  fun readsAPageCountThatIsOnlyAnUnsignedInt() {
    assertEquals(0xFFFFFFFFL, DatabaseHeader.pages(firstPage(-1), key))
  }

  // A database in WAL mode records format 2 for both, which the fixture (rollback journal) never does.
  @Test
  fun readsThePageCountOfAWalModeHeader() {
    assertEquals(5L, DatabaseHeader.pages(firstPage(5, write = 2, read = 2), key))
  }

  @Test
  fun aHeaderWhoseTwoFormatBytesDifferIsNoAnswer() {
    assertNull(DatabaseHeader.pages(firstPage(5, write = 1, read = 2), key))
  }

  @Test
  fun aHeaderThatDoesNotDecryptIsNoAnswer() {
    assertNull(DatabaseHeader.pages(firstPage(5, withKey = ByteArray(32) { 0xb2.toByte() }), key))
    assertNull(DatabaseHeader.pages(firstPage(5, pageSize = 1024), key))
    assertNull(DatabaseHeader.pages(firstPage(5, reserve = 48), key))
    assertNull(DatabaseHeader.pages(firstPage(0), key))
    assertNull(DatabaseHeader.pages(firstPage(5).copyOf(100), key))
  }

  @Test
  fun aFileIsShortOnceCutOnAPageBoundaryOrInsideAPage() {
    assertFalse(DatabaseHeader.isShort(fileOf(fixture), key)!!)
    assertTrue(DatabaseHeader.isShort(fileOf(fixture.copyOf(11 * 4096)), key)!!)
    assertTrue(DatabaseHeader.isShort(fileOf(fixture.copyOf(11 * 4096 + 7)), key)!!)
  }

  @Test
  fun aFileLongerThanItsHeaderSaysIsNotShort() {
    assertFalse(DatabaseHeader.isShort(fileOf(fixture.copyOf(14 * 4096)), key)!!)
  }

  @Test
  fun aFileWithNoReadableHeaderIsNoAnswer() {
    assertNull(DatabaseHeader.isShort(fileOf(ByteArray(100)), key))
    assertNull(DatabaseHeader.isShort(fileOf(ByteArray(4096 * 3)), key))
    assertNull(DatabaseHeader.isShort(fileOf(fixture), ByteArray(32) { 0xb2.toByte() }))
  }

  @Test
  fun aCutFileWithAWalBesideItIsNoAnswer() {
    val db = fileOf(fixture.copyOf(11 * 4096))
    assertTrue(DatabaseHeader.isShort(db, key)!!)
    File(db.path + "-wal").writeBytes(ByteArray(32))
    assertNull(DatabaseHeader.isShort(db, key))
  }

  @Test
  fun anEmptyWalBesideACutFileChangesNothing() {
    val db = fileOf(fixture.copyOf(11 * 4096))
    File(db.path + "-wal").writeBytes(ByteArray(0))
    assertTrue(DatabaseHeader.isShort(db, key)!!)
  }
}

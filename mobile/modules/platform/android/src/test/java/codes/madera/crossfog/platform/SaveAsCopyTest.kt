package codes.madera.crossfog.platform

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class SaveAsCopyTest {
  private fun bytes(n: Int) = ByteArray(n) { (it * 31 + 7).toByte() }

  @Test
  fun copiesAllBytesAcrossSeveralBuffers() {
    val data = bytes(2_500_000)
    val out = ByteArrayOutputStream()
    val r = SaveAs.copy(ByteArrayInputStream(data), out)
    assertEquals(data.size.toLong(), r.size)
    assertArrayEquals(data, out.toByteArray())
  }

  @Test
  fun reportsTheFirstSixteenBytes() {
    val data = bytes(100)
    val r = SaveAs.copy(ByteArrayInputStream(data), ByteArrayOutputStream())
    assertArrayEquals(data.copyOf(16), r.head)
  }

  @Test
  fun headIsShortForAShortFile() {
    val r = SaveAs.copy(ByteArrayInputStream(bytes(5)), ByteArrayOutputStream())
    assertEquals(5, r.head.size)
  }

  @Test
  fun anEmptyInputCopiesNothing() {
    val r = SaveAs.copy(ByteArrayInputStream(ByteArray(0)), ByteArrayOutputStream())
    assertEquals(0L, r.size)
    assertEquals(0, r.head.size)
  }

  @Test
  fun headIsCompleteWhenTheStreamDeliversInSmallReads() {
    val data = bytes(64)
    val trickle = object : InputStream() {
      private var pos = 0
      override fun read() = if (pos < data.size) data[pos++].toInt() and 0xff else -1
      override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (pos >= data.size) return -1
        val n = minOf(3, len, data.size - pos)
        data.copyInto(b, off, pos, pos + n)
        pos += n
        return n
      }
    }
    val r = SaveAs.copy(trickle, ByteArrayOutputStream())
    assertArrayEquals(data.copyOf(16), r.head)
  }

  @Test(expected = IOException::class)
  fun aFailingStreamPropagates() {
    val failing = object : InputStream() {
      override fun read() = throw IOException("boom")
    }
    SaveAs.copy(failing, ByteArrayOutputStream())
  }

  private var deleted = false
  private val written = ByteArrayOutputStream()
  private val reported = mutableListOf<String>()

  private fun save(
    source: () -> Pair<InputStream, Long> = { ByteArrayInputStream(bytes(10)) to 10L },
    target: () -> OutputStream = { written },
    targetSize: () -> Long?,
  ) = SaveAs.save(source, target, targetSize, { deleted = true }) { reported += it }

  // The copy's own failure is what comes out, whatever the look at the target does.
  private fun failedBeforeTheTargetIsOpen(targetSize: () -> Long?) {
    val failure = IOException("gone")
    var opened = false
    val thrown = assertThrows(IOException::class.java) {
      save(source = { throw failure }, target = { written.also { opened = true } }, targetSize = targetSize)
    }
    assertSame(failure, thrown)
    assertFalse(opened)
  }

  @Test
  fun aSavedCopyIsNotDeleted() {
    assertEquals(10L, save { 0L })
    assertArrayEquals(bytes(10), written.toByteArray())
    assertFalse(deleted)
  }

  @Test
  fun aMissingSourceKeepsADocumentThatHasBytes() {
    failedBeforeTheTargetIsOpen { 1L }
    assertFalse(deleted)
  }

  @Test
  fun aMissingSourceDeletesAnEmptyDocument() {
    failedBeforeTheTargetIsOpen { 0L }
    assertTrue(deleted)
  }

  @Test
  fun aDocumentOfNoKnownSizeStays() {
    failedBeforeTheTargetIsOpen { null }
    assertFalse(deleted)
    assertTrue(reported.isEmpty())
  }

  @Test
  fun aDocumentWhoseSizeCannotBeAskedStaysAndOnlyTheClassIsLogged() {
    failedBeforeTheTargetIsOpen { throw SecurityException("no access to a made-up document") }
    assertFalse(deleted)
    assertEquals(listOf("could not tell the size of a document after a failed save: SecurityException"), reported)
  }

  @Test
  fun aTargetThatDoesNotOpenKeepsItsBytes() {
    assertThrows(IOException::class.java) { save(target = { throw IOException("read only") }) { 5L } }
    assertFalse(deleted)
  }

  @Test
  fun aHalfWrittenDocumentIsDeleted() {
    val failing = object : InputStream() {
      private var reads = 0
      override fun read() = if (reads++ < 3) 1 else throw IOException("boom")
    }
    assertThrows(IOException::class.java) { save(source = { failing to 10L }) { 5L } }
    assertTrue(deleted)
  }

  @Test
  fun aCopyOfTheWrongLengthIsDeletedAlsoWhenTheDocumentHadBytes() {
    assertThrows(IOException::class.java) { save(source = { ByteArrayInputStream(bytes(10)) to 11L }) { 5L } }
    assertTrue(deleted)
  }
}

package codes.madera.crossfog.platform

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.FileNotFoundException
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

  private val modes = mutableListOf<String>()
  private val steps = mutableListOf<String>()

  // What was opened: its size is null for a pipe, and a failing cut leaves it as it was.
  private inner class FakeDocument(private var size: Long?, private val cutFails: Exception? = null) : OpenDocument {
    override val output = object : OutputStream() {
      override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)
      override fun write(b: ByteArray, off: Int, len: Int) {
        if (steps.lastOrNull() != "write") steps += "write"
        written.write(b, off, len)
      }
    }

    override fun fileSize() = size

    override fun cut() {
      steps += "cut"
      cutFails?.let { throw it }
      size = 0
    }

    override fun close() {
      steps += "close"
    }
  }

  private fun save(
    source: () -> Pair<InputStream, Long> = { ByteArrayInputStream(bytes(10)) to 10L },
    target: (String) -> OpenDocument? = { FakeDocument(0) },
    targetSize: () -> Long?,
  ) = SaveAs.save(source, { mode -> modes += mode; target(mode) }, targetSize, { deleted = true }) { reported += it }

  // A provider that refuses "wt" by throwing [refusal] and opens "w".
  private fun refusingWt(refusal: Exception, size: Long? = 100): (String) -> OpenDocument? =
    { mode -> if (mode == "wt") throw refusal else FakeDocument(size) }

  // Gives one byte and then fails, or fails at once.
  private fun failingSource(afterAByte: Boolean): () -> Pair<InputStream, Long> = {
    object : InputStream() {
      private var reads = 0
      override fun read() = throw UnsupportedOperationException()
      override fun read(b: ByteArray): Int = if (afterAByte && reads++ == 0) 1 else throw IOException("boom")
    } to 10L
  }

  // The copy's own failure is what comes out, whatever the look at the target does.
  private fun failedBeforeTheTargetIsOpen(targetSize: () -> Long?) {
    val failure = IOException("gone")
    val thrown = assertThrows(IOException::class.java) { save(source = { throw failure }, targetSize = targetSize) }
    assertSame(failure, thrown)
    assertTrue(modes.isEmpty())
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
  fun aSaveOpensWithWtAndClosesWhatItOpened() {
    save { 0L }
    assertEquals(listOf("wt"), modes)
    assertEquals(listOf("write", "close"), steps)
  }

  @Test
  fun aFileThatWtDidNotCutIsCutBeforeTheFirstByte() {
    save(target = { FakeDocument(100) }) { 100L }
    assertEquals(listOf("cut", "write", "close"), steps)
  }

  @Test
  fun eachWayToRefuseWtLeadsToWAndACut() {
    for (refusal in listOf(FileNotFoundException(), IllegalArgumentException(), UnsupportedOperationException())) {
      modes.clear()
      steps.clear()
      written.reset()
      assertEquals(10L, save(target = refusingWt(refusal)) { 100L })
      assertEquals(listOf("wt", "w"), modes)
      assertEquals(listOf("cut", "write", "close"), steps)
      assertArrayEquals(bytes(10), written.toByteArray())
    }
    assertFalse(deleted)
  }

  @Test
  fun anyOtherFailureToOpenIsNotTriedAgain() {
    for (failure in listOf(SecurityException(), IOException("read only"))) {
      modes.clear()
      val thrown = assertThrows(failure.javaClass) { save(target = { throw failure }) { 5L } }
      assertSame(failure, thrown)
      assertEquals(listOf("wt"), modes)
    }
    assertFalse(deleted)
  }

  @Test
  fun aRefusalOfWTooFailsTheSaveAndKeepsTheFile() {
    val second = FileNotFoundException("w")
    val thrown = assertThrows(FileNotFoundException::class.java) {
      save(target = { mode -> throw if (mode == "w") second else UnsupportedOperationException() }) { 5L }
    }
    assertSame(second, thrown)
    assertFalse(deleted)
  }

  @Test
  fun aProviderThatGivesNothingIsNotTriedAgain() {
    assertThrows(IOException::class.java) { save(target = { null }) { 5L } }
    assertEquals(listOf("wt"), modes)
    assertFalse(deleted)
  }

  @Test
  fun aCutThatFailsWritesNothingAndKeepsTheFile() {
    val failure = IOException("cannot cut")
    val thrown = assertThrows(IOException::class.java) { save(target = { FakeDocument(100, failure) }) { 100L } }
    assertSame(failure, thrown)
    assertEquals(listOf("cut", "close"), steps)
    assertFalse(deleted)
  }

  @Test
  fun aCutOrEmptyFileIsDeletedThoughNoByteWentOut() {
    for (size in listOf(0L, 100L)) {
      deleted = false
      assertThrows(IOException::class.java) {
        save(source = failingSource(afterAByte = false), target = { FakeDocument(size) }) { null }
      }
      assertTrue(deleted)
    }
  }

  @Test
  fun aPipeIsWrittenWithoutACut() {
    assertEquals(10L, save(target = { FakeDocument(null) }) { null })
    assertEquals(listOf("write", "close"), steps)
    assertArrayEquals(bytes(10), written.toByteArray())
  }

  @Test
  fun aPipeCountsAsBegunWhenItOpens() {
    assertThrows(IOException::class.java) {
      save(source = failingSource(afterAByte = false), target = { FakeDocument(null) }) { null }
    }
    assertTrue(deleted)
  }

  @Test
  fun aHalfWrittenDocumentIsDeletedAndClosed() {
    assertThrows(IOException::class.java) { save(source = failingSource(afterAByte = true)) { 5L } }
    assertTrue(deleted)
    assertEquals(listOf("write", "close"), steps)
  }

  @Test
  fun aCopyOfTheWrongLengthIsDeletedAlsoWhenTheDocumentHadBytes() {
    assertThrows(IOException::class.java) {
      save(source = { ByteArrayInputStream(bytes(10)) to 11L }, target = { FakeDocument(100) }) { 5L }
    }
    assertTrue(deleted)
  }
}

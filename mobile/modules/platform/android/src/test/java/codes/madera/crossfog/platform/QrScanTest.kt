package codes.madera.crossfog.platform

import codes.madera.crossfog.link.QrPayload
import com.google.zxing.BarcodeFormat
import com.google.zxing.common.BitMatrix
import com.google.zxing.oned.Code128Writer
import com.google.zxing.qrcode.QRCodeWriter
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.sin
import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

private const val DARK = 30
private const val LIGHT = 220

/** Codes and log lines are compared with a boolean: a failure of assertEquals would print them into the report. */
class QrScanTest {
  private val longest = payload("tcp:255.255.255.255:65535")
  private val shortest = payload("rfcomm")

  private var codes = mutableListOf<String>()
  private var others = 0
  private val logged = mutableListOf<String>()

  private fun scan(read: (LumaFrame) -> String? = ::readQr) = QrScan({ codes += it }, { others++ }, { logged += it }, read)

  private fun payload(hint: String) = QrPayload(ByteArray(32) { (it * 7 + 3).toByte() }, ByteArray(16) { (it * 11 + 5).toByte() }, hint).encode()

  /** At error correction level L, with the four light modules around it that a QR needs. */
  private fun qr(text: String): BitMatrix = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, 0, 0)

  /** [matrix] in the middle of a light frame, turned by [degrees] and [shift] pixels off. Each pixel is the mean of 16 points, as on a sensor. */
  private fun draw(matrix: BitMatrix, pxPerModule: Double, degrees: Int = 0, shift: Double = 0.0, dark: Int = DARK, light: Int = LIGHT): LumaFrame {
    val width = ceil(matrix.width * pxPerModule * 1.5).toInt() + 7
    val height = ceil(maxOf(matrix.height, matrix.width) * pxPerModule * 1.5).toInt() + 2
    val angle = Math.toRadians(degrees.toDouble())
    val bytes = ByteArray(width * height)
    for (y in 0 until height) for (x in 0 until width) {
      var sum = 0
      for (sub in 0 until 16) {
        val dx = (x + shift + (sub % 4 + 0.5) / 4 - width / 2.0) / pxPerModule
        val dy = (y + shift + (sub / 4 + 0.5) / 4 - height / 2.0) / pxPerModule
        val col = floor(cos(angle) * dx + sin(angle) * dy + matrix.width / 2.0).toInt()
        val row = floor(cos(angle) * dy - sin(angle) * dx + matrix.height / 2.0).toInt()
        val isDark = col in 0 until matrix.width && row in 0 until matrix.height && matrix.get(col, row)
        sum += if (isDark) dark else light
      }
      bytes[y * width + x] = (sum / 16).toByte()
    }
    return LumaFrame(bytes, width, height, width)
  }

  private fun LumaFrame.map(value: (x: Int, y: Int) -> Int) =
    LumaFrame(ByteArray(bytes.size) { value(it % width, it / width).toByte() }, width, height, width)

  private fun LumaFrame.at(x: Int, y: Int) = bytes[y.coerceIn(0, height - 1) * width + x.coerceIn(0, width - 1)].toInt() and 255

  /** The same image with [padding] bytes of rubbish after each row, and after the last one only [lastPadding] of them. */
  private fun LumaFrame.padded(padding: Int, lastPadding: Int): LumaFrame {
    val stride = width + padding
    val rubbish = Random(5)
    val out = ByteArray(stride * (height - 1) + width + lastPadding) { rubbish.nextInt(256).toByte() }
    for (y in 0 until height) bytes.copyInto(out, y * stride, y * width, (y + 1) * width)
    return LumaFrame(out, width, height, stride)
  }

  private fun assertReads(what: String, text: String, frame: LumaFrame) {
    codes.clear()
    scan().frame(frame)
    assertTrue(what, codes.size == 1 && codes[0] == text)
    assertEquals(what, 0, others)
  }

  private fun assertNothing(what: String, frame: LumaFrame) {
    scan().frame(frame)
    assertTrue(what, codes.isEmpty() && others == 0 && logged.isEmpty())
  }

  @Test
  fun theLongestAndTheShortestCodeAreReadAtEachSizeAndAngle() {
    assertTrue("lengths", longest.length == 103 && shortest.length == 84)
    // Version 5: 37 modules and the light ones around them.
    assertEquals(37 + 8, qr(longest).width)
    for ((name, text) in listOf("longest" to longest, "shortest" to shortest)) {
      for (px in listOf(3, 4, 7)) for (degrees in listOf(0, 15, 90, 180, 270)) {
        // ZXing misjudges the size of a module now and then, and such a frame shows nothing. Of the drawings here it
        // happens with the shortest code at 3 and 4 px only, upright or turned by 90 degrees.
        val needed = if (text == shortest && px < 7) 3 else 4
        val read = listOf(0.0, 0.25, 0.5, 0.75).count { readQr(draw(qr(text), px.toDouble(), degrees, it)) == text }
        assertTrue("$name, $px px, $degrees degrees: $read of 4 frames", read >= needed)
      }
    }
  }

  @Test
  fun aPaddedFrameIsReadAlsoWithAShortLastRow() {
    val image = draw(qr(longest), 4.0)
    assertReads("whole last row", longest, image.padded(53, 53))
    assertReads("short last row", longest, image.padded(53, 0))
  }

  /** Without TRY_HARDER ZXing looks at every 23rd row of a frame this tall, and steps over a code this small. */
  @Test
  fun aSmallCodeInATallFrameIsRead() {
    val read = listOf(0.0, 0.25, 0.5, 0.75).count { shift ->
      val code = draw(qr(longest), 3.0, shift = shift)
      val frame = ByteArray(1000 * 3000) { LIGHT.toByte() }
      for (y in 0 until code.height) code.bytes.copyInto(frame, (y + 1401) * 1000 + 300, y * code.width, (y + 1) * code.width)
      readQr(LumaFrame(frame, 1000, 3000, 1000)) == longest
    }
    assertTrue("$read of 4 frames", read >= 3)
  }

  @Test
  fun aSlightlyBlurredAPaleAndAnUnevenlyLitCodeIsRead() {
    val sharp = draw(qr(longest), 4.0)
    val blurred = sharp.map { x, y -> (-1..1).sumOf { dy -> (-1..1).sumOf { dx -> sharp.at(x + dx, y + dy) } } / 9 }
    assertReads("blur over 3 px", longest, blurred)
    // Black at 55 % of white's brightness. Much paler is not read: a flat light area counts as light only down to
    // half its brightness, and the code's edge is judged with the area around it.
    assertReads("low contrast", longest, draw(qr(longest), 4.0, dark = 110, light = 200))
    // From a third of the light at the left edge to all of it at the right.
    assertReads("uneven light", longest, sharp.map { x, y -> sharp.at(x, y) * (sharp.width + 2 * x) / (3 * sharp.width) })
  }

  @Test
  fun whatHoldsNoQrIsNothingAndThrowsNothing() {
    val noise = Random(1)
    assertNothing("noise", LumaFrame(ByteArray(320 * 240) { noise.nextInt(256).toByte() }, 320, 240, 320))
    assertNothing("one grey", LumaFrame(ByteArray(320 * 240) { 128.toByte() }, 320, 240, 320))
    assertNothing("no bytes", LumaFrame(ByteArray(0), 0, 0, 0))
    assertNothing("one pixel", LumaFrame(ByteArray(1), 1, 1, 1))
    val bars = Code128Writer().encode("0123456789", BarcodeFormat.CODE_128, 0, 60)
    assertNothing("Code 128", draw(bars, 3.0))
  }

  @Test
  fun aBufferThatIsTooShortOrAStrideUnderTheWidthIsNothing() {
    val image = draw(qr(longest), 4.0).padded(53, 0)
    assertNothing("one byte short", LumaFrame(image.bytes.copyOf(image.bytes.size - 1), image.width, image.height, image.rowStride))
    assertNothing("a stride under the width", LumaFrame(image.bytes, image.width, image.height, image.width - 1))
    assertNothing("sizes whose product overflows", LumaFrame(ByteArray(10), 10, 65_537, 65_536))
  }

  @Test
  fun anyOtherQrIsToldOnceWithoutItsTextAndTheScanGoesOn() {
    val scan = scan()
    scan.frame(draw(qr("WIFI:T:WPA;S:made-up;P:made-up;;"), 4.0))
    assertEquals(1, others)
    scan.frame(draw(qr(longest.replaceFirst("crossfog:1:", "crossfog:2:")), 4.0))
    assertEquals(1, others)
    assertTrue("no text is handed on", codes.isEmpty())
    scan.frame(draw(qr(longest), 4.0))
    assertTrue("the code after them", codes.size == 1 && codes[0] == longest)
    assertTrue("nothing logged", logged.isEmpty())
  }

  @Test
  fun aCodeOfALaterVersionIsAnotherQr() {
    scan().frame(draw(qr(longest.replaceFirst("crossfog:1:", "crossfog:2:")), 4.0))
    assertTrue("told as other", codes.isEmpty() && others == 1)
  }

  @Test
  fun theFirstCodeIsReportedOnceAndLaterFramesAreNotRead() {
    var reads = 0
    val scan = scan { reads++; if (reads == 1) longest else shortest }
    val frame = LumaFrame(ByteArray(1), 1, 1, 1)
    repeat(3) { scan.frame(frame) }
    assertTrue("the first code only", codes.size == 1 && codes[0] == longest)
    assertEquals(1, reads)
  }

  @Test
  fun twoFramesReadAtOnceGiveOneReport() {
    lateinit var scan: QrScan
    var inner = false
    scan = scan {
      // The second frame is read and reported while the first is still being read.
      if (!inner) {
        inner = true
        scan.frame(it)
      }
      longest
    }
    scan.frame(LumaFrame(ByteArray(1), 1, 1, 1))
    assertEquals(1, codes.size)
  }

  @Test
  fun nothingIsReportedOnceStoppedAlsoForAFrameThatIsBeingRead() {
    val answers = listOf<() -> String?>({ longest }, { "another" }, { throw IllegalStateException() })
    for (answer in answers) {
      val reading = CountDownLatch(1)
      val goOn = CountDownLatch(1)
      val scan = scan {
        reading.countDown()
        goOn.await(WAIT_S, TimeUnit.SECONDS)
        answer()
      }
      val frames = thread { scan.frame(LumaFrame(ByteArray(1), 1, 1, 1)) }
      assertTrue(reading.await(WAIT_S, TimeUnit.SECONDS))
      assertFalse(scan.stopped)
      // Returns although the read still waits.
      scan.stop()
      assertTrue(scan.stopped)
      goOn.countDown()
      frames.join(TimeUnit.SECONDS.toMillis(WAIT_S))
      assertFalse(frames.isAlive)
    }
    assertTrue("nothing told, nothing logged", codes.isEmpty() && others == 0 && logged.isEmpty())
  }

  @Test
  fun aFrameAfterTheStopIsNotRead() {
    var reads = 0
    val scan = scan { reads++; longest }
    scan.stop()
    scan.frame(LumaFrame(ByteArray(1), 1, 1, 1))
    assertEquals(0, reads)
  }

  @Test
  fun aStopDuringAReportReturnsOnlyAfterIt() {
    for (text in listOf("another", longest)) {
      val reporting = CountDownLatch(1)
      val goOn = CountDownLatch(1)
      val report = {
        reporting.countDown()
        goOn.await(WAIT_S, TimeUnit.SECONDS)
        Unit
      }
      val scan = QrScan({ report() }, report, { logged += it }) { text }
      val frames = thread { scan.frame(LumaFrame(ByteArray(1), 1, 1, 1)) }
      assertTrue(reporting.await(WAIT_S, TimeUnit.SECONDS))
      val stop = thread { scan.stop() }
      val limit = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_S)
      while (stop.state != Thread.State.BLOCKED && stop.isAlive && System.nanoTime() < limit) Thread.sleep(1)
      assertEquals("the stop waits", Thread.State.BLOCKED, stop.state)
      goOn.countDown()
      for (it in listOf(stop, frames)) {
        it.join(TimeUnit.SECONDS.toMillis(WAIT_S))
        assertFalse(it.isAlive)
      }
      assertTrue(scan.stopped)
    }
  }

  @Test
  fun aReaderThatThrowsIsLoggedOnceByItsClassAndTheScanGoesOn() {
    var reads = 0
    val scan = scan { if (++reads < 4) throw IllegalStateException(longest) else longest }
    val frame = LumaFrame(ByteArray(1), 1, 1, 1)
    repeat(3) { scan.frame(frame) }
    assertTrue("the class and nothing else", logged == listOf("qr: IllegalStateException"))
    scan.frame(frame)
    assertEquals(1, codes.size)
  }

  @Test
  fun aCodeWhoseReportThrowsIsReportedAgainAtTheNextFrame() {
    var reports = 0
    val scan = QrScan({ if (++reports == 1) throw IllegalStateException(longest) else codes += it }, { others++ }, { logged += it }) { longest }
    repeat(3) { scan.frame(LumaFrame(ByteArray(1), 1, 1, 1)) }
    assertEquals(2, reports)
    assertTrue("the code, once", codes.size == 1 && codes[0] == longest)
    assertTrue("the class and nothing else", logged == listOf("qr: IllegalStateException"))
  }

  @Test
  fun anotherQrWhoseReportThrowsIsToldAtTheNextFrameAndTheScanGoesOn() {
    val texts = ArrayDeque(listOf("another", "another", "another", longest))
    val scan = QrScan({ codes += it }, { if (++others == 1) throw IllegalStateException("another") }, { logged += it }) { texts.removeFirst() }
    repeat(4) { scan.frame(LumaFrame(ByteArray(1), 1, 1, 1)) }
    assertEquals(2, others)
    assertEquals(1, codes.size)
    assertTrue("the class and nothing else", logged == listOf("qr: IllegalStateException"))
  }
}

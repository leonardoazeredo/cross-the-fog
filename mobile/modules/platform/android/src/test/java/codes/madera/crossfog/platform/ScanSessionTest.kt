package codes.madera.crossfog.platform

import androidx.camera.core.CameraState
import androidx.camera.core.CameraState.ERROR_CAMERA_DISABLED
import androidx.camera.core.CameraState.ERROR_CAMERA_FATAL_ERROR
import androidx.camera.core.CameraState.ERROR_CAMERA_IN_USE
import androidx.camera.core.CameraState.ERROR_CAMERA_REMOVED
import androidx.camera.core.CameraState.ERROR_OTHER_RECOVERABLE_ERROR
import androidx.camera.core.CameraState.ERROR_STREAM_CONFIG
import androidx.camera.core.CameraState.Type
import androidx.camera.core.CameraState.Type.CLOSED
import androidx.camera.core.CameraState.Type.CLOSING
import androidx.camera.core.CameraState.Type.OPEN
import androidx.camera.core.CameraState.Type.OPENING
import androidx.camera.core.CameraState.Type.PENDING_OPEN
import androidx.camera.core.ImageProxy
import codes.madera.crossfog.link.QrPayload
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import java.lang.reflect.Proxy
import java.nio.ByteBuffer
import java.util.concurrent.ExecutionException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** The scanned text is compared with a boolean: a failure of assertEquals would print it into the report. */
class ScanSessionTest {
  private val code = QrPayload(ByteArray(32) { 1 }, ByteArray(16) { 2 }, "rfcomm").encode()
  private val frame = LumaFrame(ByteArray(1), 1, 1, 1)

  /** The main thread: what was posted, and what waits for its time. */
  private val posted = ArrayDeque<() -> Unit>()
  private val waiting = mutableListOf<Pair<Long, () -> Unit>>()
  private var now = 0L

  private fun runPosted() {
    while (posted.isNotEmpty()) posted.removeFirst()()
  }

  private fun passTo(time: Long) {
    while (true) {
      val next = waiting.filter { it.first <= time }.minByOrNull { it.first } ?: break
      waiting.remove(next)
      now = next.first
      next.second()
    }
    now = time
  }

  private inner class Rig(vararg texts: String?) {
    val events = mutableListOf<String>()
    private var frames = ArrayDeque(texts.toList())
    val session = ScanSession(
      post = { posted += it },
      later = { delayMs, block -> waiting += now + delayMs to block },
      onScanned = { events += if (it == code) "code" else "wrong text" },
      onOtherQr = { events += "other" },
      onCameraFailed = { events += "failed at $now" },
      log = { events += it },
      read = { frames.removeFirst() },
    )

    val isOver get() = "released" in events

    init {
      session.willTake { events += "released" }
    }
  }

  private class Broken : Exception("made-up detail")

  @Test
  fun aCodeIsToldOnceTheMainThreadHasReleasedTheCamera() {
    val rig = Rig(code, code)
    rig.session.frame { frame }
    rig.session.frame { frame }
    assertEquals(emptyList<String>(), rig.events)
    assertFalse(rig.isOver)
    runPosted()
    assertEquals(listOf("released", "code"), rig.events)
    assertTrue(rig.isOver)
  }

  @Test
  fun anotherQrIsToldAndTheScanGoesOn() {
    val rig = Rig("another", null, code)
    rig.session.frame { frame }
    runPosted()
    assertEquals(listOf("other"), rig.events)
    assertFalse(rig.session.hasTold)
    repeat(2) { rig.session.frame { frame } }
    runPosted()
    assertEquals(listOf("other", "released", "code"), rig.events)
  }

  /** The stop comes on the main thread, after the analysis thread has posted and before the post has run. */
  @Test
  fun aStopBeforeThePostHasRunKeepsACodeAndAnotherQrFromBeingTold() {
    for (text in listOf(code, "another")) {
      val rig = Rig(text)
      rig.session.frame { frame }
      rig.session.stop()
      runPosted()
      assertEquals(listOf("released"), rig.events)
    }
  }

  @Test
  fun itEndsOnce() {
    val stopped = Rig()
    repeat(2) { stopped.session.stop() }
    assertEquals(listOf("released"), stopped.events)
    val failed = Rig(code)
    failed.session.frame { frame }
    failed.session.step { throw Broken() }
    failed.session.stop()
    runPosted()
    assertEquals(listOf("camera: Broken", "released", "failed at 0"), failed.events)
  }

  /** The camera provider can answer when the view has long stopped. */
  @Test
  fun nothingIsBoundAfterTheEnd() {
    val rig = Rig()
    rig.session.step { rig.events += "bound" }
    rig.session.stop()
    rig.session.step { rig.events += "bound too late" }
    assertEquals(listOf("bound", "released"), rig.events)
  }

  @Test
  fun aBindThatFailsHalfwayGivesBackWhatItTook() {
    val rig = Rig()
    rig.session.step {
      rig.session.willTake { rig.events += "unbound" }
      throw Broken()
    }
    assertEquals(listOf("camera: Broken", "unbound", "released", "failed at 0"), rig.events)
  }

  @Test
  fun theLastThingTakenGoesFirstAndOneThatFailsKeepsNoOther() {
    val rig = Rig(code)
    rig.session.willTake { throw Broken() }
    rig.session.willTake { rig.events += "last" }
    rig.session.frame { frame }
    runPosted()
    assertEquals(listOf("last", "not given back: Broken", "released", "code"), rig.events)
  }

  /** Nothing would give it back. */
  @Test
  fun nothingCanBeTakenAfterTheEnd() {
    val rig = Rig()
    rig.session.stop()
    assertThrows(IllegalStateException::class.java) { rig.session.willTake {} }
  }

  /** The camera provider tells its failure wrapped. */
  @Test
  fun aWrappedFailureIsLoggedWithTheClassOfItsCause() {
    val rig = Rig()
    rig.session.step { throw ExecutionException("made-up detail", Broken()) }
    assertEquals(listOf("camera: ExecutionException, Broken", "released", "failed at 0"), rig.events)
  }

  @Test
  fun aFrameThatCannotBeTakenIsACameraThatFailedAndNeverAThrow() {
    for (thrown in listOf(Broken(), OutOfMemoryError("made-up detail"))) {
      val rig = Rig()
      repeat(2) { rig.session.frame { throw thrown } }
      assertEquals(emptyList<String>(), rig.events)
      runPosted()
      assertEquals(listOf("camera: ${thrown.javaClass.simpleName}", "released", "failed at 0"), rig.events)
    }
  }

  private var closed = 0

  /**
   * CameraX's image over [rows], which are padded to [rowStride] but for the last. As with CameraX's own, the buffer has
   * no array, two planes of colour follow, and nothing can be had of it once it is closed.
   */
  private fun image(width: Int, rows: List<ByteArray>, rowStride: Int): ImageProxy {
    val buffer = ByteBuffer.allocateDirect(rowStride * (rows.size - 1) + width)
    for ((y, row) in rows.withIndex()) {
      buffer.position(y * rowStride)
      buffer.put(row)
    }
    buffer.rewind()
    val brightness = standIn<ImageProxy.PlaneProxy> {
      when (it) {
        "getBuffer" -> buffer
        "getRowStride" -> rowStride
        "getPixelStride" -> 1
        else -> error(it)
      }
    }
    val colour = standIn<ImageProxy.PlaneProxy> { error("$it of a colour") }
    return image(width, rows.size, { buffer.limit(0) }) { arrayOf(brightness, colour, colour) }
  }

  private fun image(width: Int, height: Int, onClose: () -> Unit = {}, planes: () -> Array<ImageProxy.PlaneProxy>): ImageProxy {
    var isOpen = true
    return standIn {
      check(isOpen) { "$it after the close" }
      when (it) {
        "getWidth" -> width
        "getHeight" -> height
        "getPlanes" -> planes()
        "close" -> {
          isOpen = false
          closed++
          onClose()
        }
        else -> error(it)
      }
    }
  }

  private inline fun <reified T> standIn(crossinline answer: (method: String) -> Any?): T =
    Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { _, method, _ -> answer(method.name) } as T

  @Test
  fun anImageIsReadWithItsRowStrideAndClosed() {
    val frames = mutableListOf<LumaFrame>()
    val session = ScanSession({ posted += it }, { _, _ -> }, {}, {}, {}, {}) { frames += it; null }
    session.image(image(2, listOf(byteArrayOf(1, 2), byteArrayOf(3, 4), byteArrayOf(5, 6)), 4))
    val read = frames.single()
    assertEquals(listOf(2, 3, 4), listOf(read.width, read.height, read.rowStride))
    assertEquals(listOf<Byte>(1, 2, 0, 0, 3, 4, 0, 0, 5, 6), read.bytes.toList())
    assertEquals(1, closed)
  }

  @Test
  fun anImageThatCannotBeReadIsClosedToo() {
    val rig = Rig()
    rig.session.image(image(2, 3) { throw IllegalStateException("made-up detail") })
    assertEquals(1, closed)
    runPosted()
    assertEquals(listOf("camera: IllegalStateException", "released", "failed at 0"), rig.events)
  }

  /** CameraX would hand on no other one, and an analysis that is being ended can still have one under way. */
  @Test
  fun anImageAfterTheStopIsClosedToo() {
    val rig = Rig(code)
    rig.session.stop()
    rig.session.image(image(1, listOf(byteArrayOf(1)), 1))
    runPosted()
    assertEquals(1, closed)
    assertEquals(listOf("released"), rig.events)
  }

  /** With the reader that the view uses. */
  @Test
  fun aCodeIsReadFromAnImageWithPaddedRows() {
    val qr = QRCodeWriter().encode(code, BarcodeFormat.QR_CODE, 0, 0)
    val rows = List(qr.height * 4) { y -> ByteArray(qr.width * 4) { x -> if (qr.get(x / 4, y / 4)) 0 else -1 } }
    val told = mutableListOf<Boolean>()
    val session = ScanSession({ posted += it }, { _, _ -> }, { told += it == code }, {}, {}, {})
    session.image(image(qr.width * 4, rows, qr.width * 4 + 24))
    runPosted()
    assertEquals(listOf(true), told)
    assertEquals(1, closed)
  }

  /** A state that CameraX tells [at] a time, or with no [type] what the app does then. */
  private class Step(val at: Long, val type: Type?, val error: Int? = null, val act: ScanSession.() -> Unit = {})

  private fun act(at: Long, what: ScanSession.() -> Unit) = Step(at, null, act = what)
  private fun away(at: Long) = act(at) { inFront(false) }
  private fun back(at: Long) = act(at) { inFront(true) }
  private fun picture(at: Long) = act(at) { image(image(1, listOf(byteArrayOf(1)), 1)) }
  private fun pictures(vararg at: Long) = at.map(::picture).toTypedArray()

  private fun state(type: Type, error: Int?) = CameraState.create(type, error?.let { CameraState.StateError.create(it) })

  /** What a view that is attached in front tells and logs within a minute when CameraX goes through [steps]. */
  private fun told(vararg steps: Step): List<String> {
    now = 0
    waiting.clear()
    val rig = Rig(*arrayOfNulls<String>(steps.size))
    rig.session.inFront(true)
    lateinit var hear: (CameraState) -> Unit
    rig.session.hearStates { hear = it }
    for (step in steps) {
      passTo(step.at)
      step.act(rig.session)
      step.type?.let { hear(state(it, step.error)) }
    }
    passTo(60_000)
    return rig.events - "released"
  }

  @Test
  fun aCameraThatOpensHasNotFailed() {
    assertEquals(emptyList<String>(), told(Step(0, CLOSED), Step(10, OPENING), Step(400, OPEN)))
    assertEquals(emptyList<String>(), told(Step(9_000, OPENING), Step(9_999, OPEN)))
  }

  @Test
  fun aCameraThatIsNotOpen10SecondsAfterTheAttachmentHasFailed() {
    val late = listOf("camera: not open in time", "failed at 10000")
    // The camera provider has not answered, so there is no state.
    assertEquals(late, told())
    // Of an error and the CLOSED after it, only the last may be heard.
    assertEquals(late, told(Step(10, OPENING), Step(120, CLOSED)))
    assertEquals(late, told(Step(10, OPENING), Step(9_000, CLOSING), Step(9_500, CLOSED), Step(9_900, OPENING)))
  }

  @Test
  fun aCameraThatClosesByItselfHas10SecondsToOpenAgain() {
    val closed = arrayOf(Step(400, OPEN), Step(9_000, CLOSING), Step(9_100, CLOSED))
    assertEquals(listOf("camera: not open in time", "failed at 19000"), told(*closed))
    assertEquals(emptyList<String>(), told(*closed, Step(18_900, OPEN)))
    // The wait before it was open is over.
    assertEquals(
      listOf("camera: not open in time", "failed at 15000"),
      told(Step(3_000, OPEN), Step(5_000, CLOSED)),
    )
  }

  private val finalErrors = listOf(ERROR_STREAM_CONFIG, ERROR_CAMERA_DISABLED, ERROR_CAMERA_REMOVED)

  @Test
  fun anErrorAfterWhichCameraXDoesNotOpenTheCameraAgainEndsTheScanAtOnce() {
    for (error in finalErrors) {
      for (type in Type.entries - OPENING) {
        assertEquals("$type", listOf("camera: error $error", "failed at 120"), told(Step(10, OPENING), Step(120, type, error)))
      }
    }
    assertEquals(
      listOf("camera: error 5", "failed at 500"),
      told(Step(100, PENDING_OPEN, ERROR_CAMERA_IN_USE), Step(500, CLOSING, ERROR_CAMERA_DISABLED)),
    )
    assertEquals(listOf("camera: error 5", "failed at 9000"), told(Step(400, OPEN), Step(9_000, CLOSED, ERROR_CAMERA_DISABLED)))
  }

  @Test
  fun anyOtherErrorLeavesTheRestOfTheTime() {
    for (error in 1..8) {
      if (error in finalErrors) continue
      for (type in listOf(CLOSING, CLOSED)) {
        assertEquals(emptyList<String>(), told(Step(10, OPENING), Step(120, type, error), Step(4_000, OPEN)))
        assertEquals(listOf("camera: not open in time, error $error", "failed at 10000"), told(Step(10, OPENING), Step(120, type, error)))
      }
    }
    assertEquals(
      listOf("camera: not open in time, error 6", "failed at 30000"),
      told(Step(2_000, OPEN), Step(20_000, CLOSED, ERROR_CAMERA_FATAL_ERROR)),
    )
  }

  @Test
  fun anErrorOfACameraThatIsStillOpeningLeavesTheRestOfTheTime() {
    for (error in finalErrors + ERROR_CAMERA_FATAL_ERROR) {
      val retried = Step(100, OPENING, error)
      assertEquals(emptyList<String>(), told(retried, Step(9_999, OPEN)))
      val late = listOf("camera: not open in time, error $error", "failed at 10000")
      assertEquals(late, told(retried))
      assertEquals(late, told(Step(9_000, OPENING, error)))
      // A state without an error does not take the error back.
      assertEquals(late, told(retried, Step(500, CLOSED)))
    }
    val disabled = Step(100, OPENING, ERROR_CAMERA_DISABLED)
    assertEquals(listOf("camera: error 5", "failed at 500"), told(disabled, Step(500, CLOSED, ERROR_CAMERA_DISABLED)))
    assertEquals(
      listOf("camera: not open in time, error 6", "failed at 10000"),
      told(disabled, Step(600, OPENING, ERROR_CAMERA_FATAL_ERROR)),
    )
  }

  @Test
  fun aCameraThatWasOpenHas10SecondsForItsRetries() {
    val again = arrayOf(Step(2_000, OPEN), Step(20_000, OPENING, ERROR_CAMERA_DISABLED))
    assertEquals(listOf("camera: not open in time, error 5", "failed at 30000"), told(*again))
    assertEquals(emptyList<String>(), told(*again, Step(29_999, OPEN)))
  }

  @Test
  fun aRecoverableErrorLeavesTheRestOfTheTimeAndIsNamedAtItsEnd() {
    assertEquals(
      listOf("camera: not open in time, error 2", "failed at 10000"),
      told(Step(100, PENDING_OPEN, ERROR_OTHER_RECOVERABLE_ERROR), Step(1_000, OPENING), Step(9_000, OPENING, ERROR_CAMERA_IN_USE)),
    )
    assertEquals(emptyList<String>(), told(Step(100, PENDING_OPEN, ERROR_CAMERA_IN_USE), Step(9_999, OPEN)))
    // Another app takes the camera from an open one.
    assertEquals(
      listOf("camera: not open in time, error 2", "failed at 30000"),
      told(Step(2_000, OPEN), Step(20_000, PENDING_OPEN, ERROR_CAMERA_IN_USE)),
    )
    // The error was of a wait that ended well.
    assertEquals(
      listOf("camera: not open in time", "failed at 30000"),
      told(Step(100, PENDING_OPEN, ERROR_CAMERA_IN_USE), Step(2_000, OPEN), Step(20_000, CLOSED)),
    )
  }

  /** After an error CameraX can open the camera again and never say so. */
  @Test
  fun aCameraThatGivesImagesHasNotFailedThoughNoOpenIsTold() {
    val retried = arrayOf(Step(10, OPENING), Step(120, CLOSING, ERROR_CAMERA_FATAL_ERROR))
    val goesOn = "camera: images but no open, error 6"
    assertEquals(listOf(goesOn), told(*retried, *pictures(3_000, 12_000, 29_000, 39_000, 41_000, 55_000)))
    // The images stop: the wait from 20 s on has none. The error is the one of the first wait.
    assertEquals(
      listOf(goesOn, "camera: not open in time, error 6", "failed at 30000"),
      told(*retried, *pictures(3_000, 9_000, 19_999)),
    )
    // An error of a later wait takes its place.
    assertEquals(
      listOf(goesOn, "camera: not open in time, error 3", "failed at 30000"),
      told(*retried, picture(9_000), Step(15_000, PENDING_OPEN, ERROR_OTHER_RECOVERABLE_ERROR), picture(16_000)),
    )
  }

  /** The search for a QR can take longer than what is left of the wait. */
  @Test
  fun anImageCountsBeforeItIsRead() {
    val failures = mutableListOf<Long>()
    val later = { delayMs: Long, block: () -> Unit -> waiting += now + delayMs to block }
    val session = ScanSession({ posted += it }, later, {}, {}, { failures += now }, {}) { passTo(12_000); null }
    session.inFront(true)
    passTo(9_000)
    session.image(image(1, listOf(byteArrayOf(1)), 1))
    assertEquals(emptyList<Long>(), failures)
    passTo(60_000)
    assertEquals(listOf(20_000L), failures)
  }

  @Test
  fun anImageFromBeforeTheCameraClosedDoesNotKeepTheScanGoing() {
    val closed = arrayOf(Step(400, OPEN), picture(4_999), Step(5_000, CLOSED))
    assertEquals(listOf("camera: not open in time", "failed at 15000"), told(*closed))
    // One that was still on its way does not end the wait, only the next one does without any.
    assertEquals(
      listOf("camera: images but no open", "camera: not open in time", "failed at 25000"),
      told(*closed, picture(5_010)),
    )
  }

  @Test
  fun imagesBeginNoTimeInTheBackgroundNorAfterTheStop() {
    assertEquals(emptyList<String>(), told(picture(1_000), away(2_000), picture(2_010)))
    // The error was told before the app was away.
    assertEquals(
      listOf("camera: images but no open", "camera: not open in time", "failed at 26000"),
      told(Step(500, PENDING_OPEN, ERROR_CAMERA_IN_USE), picture(1_000), away(4_000), back(6_000), picture(7_000)),
    )
    // Whatever still waits holds the view.
    now = 0
    waiting.clear()
    val rig = Rig(null)
    rig.session.inFront(true)
    rig.session.image(image(1, listOf(byteArrayOf(1)), 1))
    rig.session.stop()
    passTo(10_000)
    assertEquals(0, waiting.size)
    assertEquals(listOf("released"), rig.events)
  }

  /** An error of an earlier scan, or an OPEN of a camera that has not been told yet to close. */
  @Test
  fun theStateThatWasThereBeforeTheBindDoesNotCount() {
    for (before in listOf(state(CLOSED, ERROR_CAMERA_DISABLED), state(CLOSED, ERROR_CAMERA_IN_USE), state(OPEN, null))) {
      now = 0
      waiting.clear()
      val rig = Rig()
      rig.session.inFront(true)
      rig.session.hearStates { it(before) }
      passTo(9_999)
      assertEquals(emptyList<String>(), rig.events)
      passTo(10_000)
      assertEquals(listOf("camera: not open in time", "released", "failed at 10000"), rig.events)
    }
  }

  @Test
  fun nothingCountsInTheBackground() {
    assertEquals(emptyList<String>(), told(away(1_000), Step(1_000, CLOSED, ERROR_CAMERA_DISABLED), Step(2_000, PENDING_OPEN, ERROR_CAMERA_IN_USE)))
    // The camera may close before the leaving is told.
    assertEquals(emptyList<String>(), told(Step(400, OPEN), Step(1_000, CLOSING), away(1_001), Step(1_100, CLOSED)))
  }

  @Test
  fun theReturnToTheFrontBeginsTheTimeAnew() {
    // The wait from before ends in the new one and says nothing.
    assertEquals(
      listOf("camera: not open in time", "failed at 16000"),
      told(Step(500, PENDING_OPEN, ERROR_CAMERA_IN_USE), away(4_000), back(6_000)),
    )
    assertEquals(
      listOf("camera: not open in time", "failed at 16000"),
      told(away(4_000), Step(5_000, OPENING, ERROR_CAMERA_DISABLED), back(6_000)),
    )
    assertEquals(emptyList<String>(), told(away(4_000), back(6_000), Step(15_999, OPEN)))
    // CameraX opens the camera anew, so the OPEN from before says nothing of it.
    assertEquals(listOf("camera: not open in time", "failed at 30000"), told(Step(400, OPEN), away(1_000), back(20_000)))
  }

  @Test
  fun nothingCountsAfterTheStop() {
    assertEquals(
      emptyList<String>(),
      told(Step(100, PENDING_OPEN, ERROR_CAMERA_IN_USE), act(200) { stop() }, Step(200, CLOSED, ERROR_CAMERA_DISABLED)),
    )
  }
}

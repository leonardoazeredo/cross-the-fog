package codes.madera.crossfog.platform

import androidx.camera.core.CameraState.ErrorType
import androidx.camera.core.CameraState.ErrorType.CRITICAL
import androidx.camera.core.CameraState.ErrorType.RECOVERABLE
import androidx.camera.core.CameraState.Type
import androidx.camera.core.CameraState.Type.CLOSED
import androidx.camera.core.CameraState.Type.CLOSING
import androidx.camera.core.CameraState.Type.OPEN
import androidx.camera.core.CameraState.Type.OPENING
import androidx.camera.core.CameraState.Type.PENDING_OPEN
import codes.madera.crossfog.link.QrPayload
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
  fun aLateReportOfAnOldViewDoesNotReachTheNextOne() {
    for (text in listOf(code, "another")) {
      val old = Rig(text)
      old.session.frame { frame }
      old.session.stop()
      val next = Rig(code)
      runPosted()
      assertEquals(listOf("released"), old.events)
      assertEquals(emptyList<String>(), next.events)
      assertFalse(next.isOver)
      next.session.frame { frame }
      runPosted()
      assertEquals(listOf("released", "code"), next.events)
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
    assertEquals(listOf("last", "camera: Broken", "released", "code"), rig.events)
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

  private class Step(val at: Long, val type: Type, val error: ErrorType? = null)

  /** Feeds [steps] to a scan in front, and tells when it said that the camera failed: null for never. */
  private fun failedAt(vararg steps: Step, act: (ScanSession, Long) -> Unit = { _, _ -> }): Long? {
    now = 0
    waiting.clear()
    val rig = Rig()
    rig.session.inFront(true)
    lateinit var hear: (Type, ErrorType?) -> Unit
    rig.session.hearStates { hear = it }
    for (step in steps) {
      passTo(step.at)
      act(rig.session, step.at)
      hear(step.type, step.error)
    }
    passTo(60_000)
    return rig.events.firstOrNull { it.startsWith("failed at ") }?.removePrefix("failed at ")?.toLong()
  }

  @Test
  fun aCameraThatOpensHasNotFailed() {
    assertEquals(null, failedAt(Step(0, CLOSED), Step(10, OPENING), Step(400, OPEN)))
    assertEquals(null, failedAt(Step(0, OPENING), Step(400, OPEN), Step(9_000, CLOSING), Step(9_100, CLOSED)))
  }

  @Test
  fun aCriticalErrorCountsAtOnce() {
    assertEquals(120L, failedAt(Step(10, OPENING), Step(120, CLOSED, CRITICAL)))
    assertEquals(500L, failedAt(Step(100, PENDING_OPEN, RECOVERABLE), Step(500, CLOSING, CRITICAL)))
    assertEquals(9_000L, failedAt(Step(400, OPEN), Step(9_000, CLOSED, CRITICAL)))
  }

  @Test
  fun aRecoverableErrorCountsWhenTheCameraIsNotOpen3SecondsLater() {
    assertEquals(3_100L, failedAt(Step(100, PENDING_OPEN, RECOVERABLE)))
    // Neither the next try nor its error begins the 3 s anew.
    assertEquals(
      3_100L,
      failedAt(Step(100, PENDING_OPEN, RECOVERABLE), Step(1_000, OPENING), Step(2_000, OPENING, RECOVERABLE), Step(3_000, PENDING_OPEN, RECOVERABLE)),
    )
    assertEquals(null, failedAt(Step(100, PENDING_OPEN, RECOVERABLE), Step(2_000, OPENING), Step(3_099, OPEN)))
    // Another app takes the camera from an open one.
    assertEquals(
      13_000L,
      failedAt(Step(100, PENDING_OPEN, RECOVERABLE), Step(2_000, OPEN), Step(10_000, PENDING_OPEN, RECOVERABLE)),
    )
  }

  @Test
  fun theStateThatWasThereBeforeTheBindDoesNotCount() {
    for (error in listOf(CRITICAL, RECOVERABLE)) {
      now = 0
      waiting.clear()
      val rig = Rig()
      rig.session.inFront(true)
      lateinit var hear: (Type, ErrorType?) -> Unit
      rig.session.hearStates {
        hear = it
        it(CLOSED, error)
      }
      passTo(60_000)
      assertEquals(emptyList<String>(), rig.events)
      hear(CLOSED, CRITICAL)
      assertEquals(listOf("released", "failed at 60000"), rig.events)
    }
  }

  @Test
  fun nothingCountsInTheBackground() {
    val away = { from: Long, to: Long -> { s: ScanSession, at: Long -> if (at == from) s.inFront(false) else if (at == to) s.inFront(true) } }
    assertEquals(null, failedAt(Step(1_000, CLOSED, CRITICAL), Step(2_000, PENDING_OPEN, RECOVERABLE), act = away(1_000, -1)))
    // The wait ends with the leaving, and is not taken up again.
    assertEquals(
      null,
      failedAt(Step(500, PENDING_OPEN, RECOVERABLE), Step(1_000, CLOSED), Step(2_000, OPENING), act = away(1_000, 2_000)),
    )
    assertEquals(
      7_000L,
      failedAt(Step(500, PENDING_OPEN, RECOVERABLE), Step(1_000, CLOSED), Step(4_000, PENDING_OPEN, RECOVERABLE), act = away(1_000, 4_000)),
    )
  }

  @Test
  fun nothingCountsAfterTheStop() {
    assertEquals(null, failedAt(Step(100, PENDING_OPEN, RECOVERABLE), Step(200, CLOSED, CRITICAL)) { s, at -> if (at == 200L) s.stop() })
  }
}

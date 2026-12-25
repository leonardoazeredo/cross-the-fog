package codes.madera.crossfog.platform

import androidx.camera.core.CameraState
import androidx.camera.core.CameraState.ERROR_CAMERA_DISABLED
import androidx.camera.core.CameraState.Type
import codes.madera.crossfog.link.QrPayload
import org.junit.Assert.assertEquals
import org.junit.Test

class ViewScanTest {
  private val code = QrPayload(ByteArray(32) { 1 }, ByteArray(16) { 2 }, "rfcomm").encode()

  /** A view over a camera provider that answers when it is told to. */
  private inner class View(private val hasActivity: Boolean = true, private val isInFront: Boolean = true) {
    val events = mutableListOf<String>()
    val sessions = mutableListOf<ScanSession>()
    val loading = ArrayDeque<() -> Unit>()

    /** What each bound session hears the camera's states with. */
    val hears = mutableListOf<(CameraState) -> Unit>()
    private val posted = ArrayDeque<() -> Unit>()
    private val waiting = mutableListOf<Pair<Long, () -> Unit>>()
    private var now = 0L

    val scan = ViewScan(::session, ::begin)

    private fun session() = ScanSession(
      post = { posted += it },
      later = { delayMs, block -> waiting += now + delayMs to block },
      onScanned = { events += "code" },
      onOtherQr = {},
      onCameraFailed = { events += "failed at $now" },
      log = {},
      read = { code },
    )

    private fun begin(session: ScanSession) {
      sessions += session
      val number = sessions.size
      check(hasActivity)
      session.willTake { events += "unwatched $number" }
      if (isInFront) session.inFront(true)
      loading += {
        session.step {
          session.willTake { events += "unbound $number" }
          events += "bound $number"
          session.hearStates { hears += it }
        }
      }
    }

    fun answer() {
      while (loading.isNotEmpty()) loading.removeFirst()()
    }

    fun passTo(time: Long) {
      while (true) {
        val next = waiting.filter { it.first <= time }.minByOrNull { it.first } ?: break
        waiting.remove(next)
        now = next.first
        next.second()
      }
      now = time
    }

    fun decodeCode(session: ScanSession) = session.frame { LumaFrame(ByteArray(1), 1, 1, 1) }

    fun runPosted() {
      while (posted.isNotEmpty()) posted.removeFirst()()
    }
  }

  private fun attached() = View().apply {
    scan.attached()
    answer()
  }

  @Test
  fun aViewThatIsAttachedAgainBeforeAnythingWasToldScansAnew() {
    val view = attached()
    view.scan.detached()
    view.scan.attached()
    view.answer()
    assertEquals(listOf("bound 1", "unbound 1", "unwatched 1", "bound 2"), view.events)
    view.decodeCode(view.sessions[1])
    view.runPosted()
    assertEquals(listOf("unbound 2", "unwatched 2", "code"), view.events.drop(4))
  }

  @Test
  fun aViewThatHasToldItsEndOrWasDestroyedNeverScansAgain() {
    val ends = listOf<View.() -> Unit>(
      {
        decodeCode(sessions[0])
        runPosted()
      },
      { passTo(10_000) },
      { scan.destroyed() },
    )
    for (end in ends) {
      val view = attached()
      view.end()
      val told = view.events.toList()
      view.scan.attached()
      view.scan.detached()
      view.scan.attached()
      view.answer()
      view.passTo(60_000)
      assertEquals(1, view.sessions.size)
      assertEquals(told, view.events)
    }
  }

  @Test
  fun aViewThatIsDestroyedAfterItWasDetachedNeverScansAgain() {
    val view = attached()
    view.scan.detached()
    val before = view.events.toList()
    view.scan.destroyed()
    view.scan.attached()
    view.answer()
    view.passTo(60_000)
    assertEquals(1, view.sessions.size)
    assertEquals(before, view.events)
  }

  /** The activity then tells no start until it comes to the front. */
  @Test
  fun aViewThatIsAttachedInTheBackgroundHasItsTimeFromTheReturnOn() {
    val view = View(isInFront = false)
    view.scan.attached()
    view.answer()
    view.hears[0](CameraState.create(Type.CLOSED, CameraState.StateError.create(ERROR_CAMERA_DISABLED)))
    view.passTo(20_000)
    assertEquals(listOf("bound 1"), view.events)
    view.sessions[0].inFront(true)
    view.passTo(29_999)
    assertEquals(listOf("bound 1"), view.events)
    view.passTo(30_000)
    assertEquals("failed at 30000", view.events.last())
  }

  @Test
  fun aViewThatCannotBeginTellsAFailure() {
    val view = View(hasActivity = false)
    view.scan.attached()
    assertEquals(listOf("failed at 0"), view.events)
  }

  @Test
  fun twoAttachesInARowAreOneSession() {
    val view = attached()
    view.scan.attached()
    view.answer()
    assertEquals(listOf("bound 1"), view.events)
    assertEquals(1, view.sessions.size)
  }

  /** The navigator does all three in one turn of the main thread, and the provider answers in a later one. */
  @Test
  fun ofTwoAttachmentsBeforeTheProviderAnswersOnlyTheLastTakesTheCamera() {
    val view = View()
    view.scan.attached()
    view.scan.detached()
    view.scan.attached()
    view.answer()
    assertEquals(listOf("unwatched 1", "bound 2"), view.events)
    view.scan.destroyed()
    assertEquals(listOf("unbound 2", "unwatched 2"), view.events.drop(2))
  }

  @Test
  fun nothingOfTheFirstSessionReachesTheSecond() {
    val view = attached()
    view.decodeCode(view.sessions[0])
    view.passTo(4_000)
    view.scan.detached()
    view.scan.attached()
    view.answer()
    view.hears[1](CameraState.create(Type.OPEN))
    val before = view.events.toList()
    view.runPosted()
    view.hears[0](CameraState.create(Type.CLOSED, CameraState.StateError.create(ERROR_CAMERA_DISABLED)))
    view.passTo(60_000)
    assertEquals(before, view.events)
    view.decodeCode(view.sessions[1])
    view.runPosted()
    assertEquals("code", view.events.last())
  }

  @Test
  fun theTimeToOpenBeginsWithTheNewAttachment() {
    val view = attached()
    view.passTo(4_000)
    view.scan.detached()
    view.passTo(6_000)
    view.scan.attached()
    view.answer()
    view.passTo(60_000)
    assertEquals("failed at 16000", view.events.last())
  }
}

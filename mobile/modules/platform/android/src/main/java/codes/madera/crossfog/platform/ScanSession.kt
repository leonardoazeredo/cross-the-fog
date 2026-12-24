package codes.madera.crossfog.platform

import androidx.camera.core.CameraState.ErrorType
import androidx.camera.core.CameraState.Type

/** How long a camera that another app holds may take to open. A guess. */
private const val OPEN_WITHIN_MS = 3_000L

/**
 * One camera view's scan as the main thread sees it. It ends once: with a code, with a camera that failed or with
 * [stop]. The end gives back what the view took before it is told, and nothing is told after it.
 *
 * All but [frame] is for the main thread. [QrScan] reports on the analysis thread and holds its monitor meanwhile, for
 * which a stop waits, so a report from there is only posted. The view may stop before the post has run, which is why
 * each post looks again.
 *
 * @param later runs a block on the main thread after a delay.
 * @param log gets the class of what was thrown, nothing else.
 */
internal class ScanSession(
  private val post: (() -> Unit) -> Unit,
  private val later: (delayMs: Long, block: () -> Unit) -> Unit,
  private val onScanned: (String) -> Unit,
  private val onOtherQr: () -> Unit,
  private val onCameraFailed: () -> Unit,
  private val log: (String) -> Unit,
  read: (LumaFrame) -> String? = ::readQr,
) {
  private val scan: QrScan = QrScan(::postCode, ::postOther, log, read)
  private var inFront = false

  /** The wait for a camera that met a recoverable error; another object for each wait. */
  private var wait: Any? = null

  /** What gives back each thing that the view took. */
  private val undo = mutableListOf<() -> Unit>()

  private val isOver: Boolean get() = scan.stopped

  /** A part of the view's binding. None runs after the end: the camera provider can answer when the view has stopped. */
  fun step(bind: () -> Unit) {
    if (isOver) return
    try {
      bind()
    } catch (e: Exception) {
      fail(e)
    }
  }

  /** Notes how a thing is given back; before it is taken, since taking it can fail halfway. */
  fun willTake(giveBack: () -> Unit) {
    undo += giveBack
  }

  /** On the analysis thread. A throw out of here would end the app, and a big picture can be too much for the memory. */
  fun frame(take: () -> LumaFrame) {
    try {
      scan.frame(take())
    } catch (e: Throwable) {
      post { fail(e) }
    }
  }

  fun stop() = end {}

  /** In the background Android takes the camera away, so no state counts there. */
  fun inFront(isInFront: Boolean) {
    inFront = isInFront
    wait = null
  }

  /**
   * CameraX tells only by the camera's states, after a bind that worked, that the camera is in use or disabled.
   * [observe] hands on the state that is there already before it returns. A state is the camera's and not this bind's,
   * so that one may be the error of an earlier scan and does not count.
   */
  fun hearStates(observe: (hear: (Type, ErrorType?) -> Unit) -> Unit) {
    var isNew = false
    observe { type, error -> if (isNew) cameraState(type, error) }
    isNew = true
  }

  private fun cameraState(type: Type, error: ErrorType?) {
    if (!inFront) return
    if (type == Type.OPEN) wait = null
    if (error == ErrorType.CRITICAL) cameraFailed()
    // CameraX goes on trying by itself, and each try can report the error again.
    if (error != ErrorType.RECOVERABLE || wait != null) return
    val mine = Any()
    wait = mine
    later(OPEN_WITHIN_MS) { if (wait === mine) cameraFailed() }
  }

  private fun postCode(text: String) = post { end { onScanned(text) } }

  private fun postOther() = post { if (!isOver) onOtherQr() }

  private fun fail(e: Throwable) {
    if (isOver) return
    log("camera: ${e.javaClass.simpleName}")
    cameraFailed()
  }

  private fun cameraFailed() = end(onCameraFailed)

  private fun end(tell: () -> Unit) {
    if (isOver) return
    scan.stop()
    release()
    tell()
  }

  /** The last thing taken goes first. One that cannot be given back does not keep the others, or the event after them. */
  private fun release() {
    for (giveBack in undo.asReversed()) {
      try {
        giveBack()
      } catch (e: Exception) {
        log("camera: ${e.javaClass.simpleName}")
      }
    }
  }
}

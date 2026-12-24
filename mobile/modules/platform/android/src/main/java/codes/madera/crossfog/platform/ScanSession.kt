package codes.madera.crossfog.platform

import androidx.camera.core.CameraState.ErrorType
import androidx.camera.core.CameraState.Type

/** How long a camera that another app holds may take to open. A guess. */
private const val OPEN_WITHIN_MS = 3_000L

/**
 * One camera view's scan as the main thread sees it. It ends once: with a code, with a camera that failed or with
 * [stop]. The end gives the camera back through [release] before it is told, and nothing is told after it.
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
  private val release: () -> Unit,
  private val onScanned: (String) -> Unit,
  private val onOtherQr: () -> Unit,
  private val onCameraFailed: () -> Unit,
  log: (String) -> Unit,
  read: (LumaFrame) -> String? = ::readQr,
) {
  private val scan: QrScan = QrScan(::postCode, ::postOther, log, read)
  private var inFront = false

  /** The wait for a camera that met a recoverable error; another object for each wait. */
  private var wait: Any? = null

  val isOver: Boolean get() = scan.stopped

  /** On the analysis thread. */
  fun frame(frame: LumaFrame) = scan.frame(frame)

  fun stop() = end {}

  fun cameraFailed() = end(onCameraFailed)

  /** In the background Android takes the camera away, so no state counts there. */
  fun inFront(isInFront: Boolean) {
    inFront = isInFront
    wait = null
  }

  /** CameraX tells only here, after a bind that worked, that the camera is in use or disabled. */
  fun cameraState(type: Type, error: ErrorType?) {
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

  private fun end(tell: () -> Unit) {
    if (isOver) return
    scan.stop()
    release()
    tell()
  }
}

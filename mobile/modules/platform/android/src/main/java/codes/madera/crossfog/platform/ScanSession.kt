package codes.madera.crossfog.platform

import androidx.camera.core.CameraState
import androidx.camera.core.CameraState.ERROR_CAMERA_DISABLED
import androidx.camera.core.CameraState.ERROR_CAMERA_REMOVED
import androidx.camera.core.CameraState.ERROR_STREAM_CONFIG
import androidx.camera.core.CameraState.Type
import androidx.camera.core.ImageProxy
import java.util.concurrent.ExecutionException

/** How long the camera may take to open. A guess; CameraX itself mostly stops trying after as long. */
private const val OPEN_WITHIN_MS = 10_000L

/**
 * The errors after which CameraX 1.6.0 does not open the camera again: the first two by
 * `Camera2CameraController.shouldRestart` in camera-camera2-pipe, and of a camera that was removed it tells nothing more
 * (`CameraStateAdapter.onRemoved` in camera-camera2). After the others it does once the camera is free, except for a
 * missing permission, whose number it shares with some of those.
 */
private val FINAL_ERRORS = setOf(ERROR_STREAM_CONFIG, ERROR_CAMERA_DISABLED, ERROR_CAMERA_REMOVED)

/**
 * One scan of a camera view as the main thread sees it. It ends once: with a code, with a camera that failed or with
 * [stop]. The end gives back what the view took before it is told, and nothing is told after it.
 *
 * All but [image] and [frame] is for the main thread. [QrScan] reports on the analysis thread and holds its monitor
 * meanwhile, for which a stop waits, so a report from there is only posted. The view may stop before the post has run,
 * which is why each post looks again.
 *
 * @param later runs a block on the main thread after a delay.
 * @param log gets the class of what was thrown or the number of CameraX's error, nothing else of either.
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

  /** The brightness of the image that is read. Only the analysis thread uses it. */
  private var bytes = ByteArray(0)

  private var inFront = false

  /** The wait for the camera to open; another object for each wait. */
  private var wait: Wait? = null

  private class Wait(
    /** The last error that CameraX told in this wait or in one that it goes on from, a number of [CameraState]. */
    var error: Int?,
  )

  /** Whether an image has come since the last wait began. */
  @Volatile
  private var hasImage = false

  private var hasLoggedImages = false

  /** What gives back each thing that the view took. */
  private val undo = mutableListOf<() -> Unit>()

  private val isOver: Boolean get() = scan.stopped

  /** Whether it ended with a code or a camera that failed. */
  var hasTold = false
    private set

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
    check(!isOver)
    undo += giveBack
  }

  /** On the analysis thread. CameraX hands on no other image until this one is closed. */
  fun image(image: ImageProxy) {
    hasImage = true
    image.use {
      frame {
        val plane = it.planes[0]
        val buffer = plane.buffer
        if (bytes.size != buffer.remaining()) bytes = ByteArray(buffer.remaining())
        buffer.get(bytes)
        LumaFrame(bytes, it.width, it.height, plane.rowStride)
      }
    }
  }

  /** On the analysis thread. A throw out of here would end the app, and a big picture can be too much for the memory. */
  fun frame(take: () -> LumaFrame) {
    try {
      scan.frame(take())
    } catch (e: Throwable) {
      post { fail(e) }
    }
  }

  fun stop() {
    if (isOver) return
    scan.stop()
    release()
  }

  /**
   * To be told from the view's attachment on, so that the wait covers a camera provider that never answers. In the
   * background Android takes the camera away, so nothing counts there; on the return CameraX opens it anew.
   */
  fun inFront(isInFront: Boolean) {
    inFront = isInFront
    wait = null
    if (isInFront) waitForOpen()
  }

  /**
   * CameraX tells only by the camera's states, after a bind that worked, that the camera is in use or disabled.
   * [observe] hands on the state that is there already before it returns. A state is the camera's and not this bind's,
   * so that one may be of an earlier scan and does not count: each bind has an OPEN of its own. To be called in the
   * same turn of the main thread as the bind, whose own first state could be there already in a later one.
   *
   * That, and what [cameraState] says of the errors, is how CameraX 1.6.0 works inside (`CameraStateAdapter`), not what
   * it promises: to be looked up again when it is updated.
   */
  fun hearStates(observe: (hear: (CameraState) -> Unit) -> Unit) {
    var isNew = false
    observe { if (isNew) cameraState(it) }
    isNew = true
  }

  private fun cameraState(state: CameraState) {
    if (!inFront) return
    if (state.type == Type.OPEN) wait = null else if (wait == null) waitForOpen()
    val error = state.error ?: return
    wait?.error = error.code
    // With OPENING, CameraX tells any error only when it is about to try again.
    if (error.code in FINAL_ERRORS && state.type != Type.OPENING) cameraFailed("error ${error.code}")
  }

  /**
   * Not only after an error: CameraX can put the CLOSED that follows one in its place before it is heard.
   *
   * A camera that gives images is open, also when CameraX does not say so: `CameraStateAdapter` drops the news of a camera
   * that its own next attempt has opened when it still holds the state for CLOSING. An image only leads to another wait
   * and does not end this one, since it can be one from before the camera closed, and then nothing would tell the failure.
   */
  private fun waitForOpen(lastError: Int? = null) {
    val mine = Wait(lastError)
    wait = mine
    hasImage = false
    later(OPEN_WITHIN_MS) {
      // Another wait after the end would hold the view for as long again.
      if (isOver || wait !== mine) return@later
      val error = mine.error?.let { ", error $it" } ?: ""
      if (!hasImage) return@later cameraFailed("not open in time$error")
      if (!hasLoggedImages) log("camera: images but no open$error")
      hasLoggedImages = true
      waitForOpen(mine.error)
    }
  }

  private fun postCode(text: String) = post { endWith { onScanned(text) } }

  private fun postOther() = post { if (!isOver) onOtherQr() }

  /** The camera provider wraps what went wrong in an [ExecutionException]. */
  private fun fail(e: Throwable) =
    cameraFailed(listOfNotNull(e, (e as? ExecutionException)?.cause).joinToString { it.javaClass.simpleName })

  private fun cameraFailed(why: String) {
    if (isOver) return
    log("camera: $why")
    endWith(onCameraFailed)
  }

  private fun endWith(tell: () -> Unit) {
    if (isOver) return
    hasTold = true
    stop()
    tell()
  }

  /** The last thing taken goes first. One that cannot be given back does not keep the others, or the event after them. */
  private fun release() {
    for (giveBack in undo.asReversed()) {
      try {
        giveBack()
      } catch (e: Exception) {
        log("not given back: ${e.javaClass.simpleName}")
      }
    }
  }
}

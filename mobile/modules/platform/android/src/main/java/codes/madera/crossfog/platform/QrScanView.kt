package codes.madera.crossfog.platform

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Size
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import androidx.camera.core.CameraSelector
import androidx.camera.core.CameraState
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.Observer
import expo.modules.kotlin.AppContext
import expo.modules.kotlin.viewevent.EventDispatcher
import expo.modules.kotlin.views.ExpoView
import java.util.concurrent.Executors

/**
 * The back camera's picture, read for the watch's QR. It begins when it is attached and ends once, as [ScanSession] says:
 * a stopped view stays stopped, and the screen mounts another one to scan again.
 *
 * Nothing is set for focus, exposure or light: CameraX focuses and exposes continuously by itself, and more exposure
 * washes out a lit watch screen.
 */
@SuppressLint("ViewConstructor")
internal class QrScanView(context: Context, appContext: AppContext) : ExpoView(context, appContext) {
  /** The text holds the pairing code. */
  private val onScanned by EventDispatcher()
  private val onOtherQr by EventDispatcher<Unit>()
  private val onCameraFailed by EventDispatcher<Unit>()

  /** React Native does not lay out the surface that PreviewView adds later. */
  override val shouldUseAndroidLayout get() = true

  private val picture = PreviewView(context)
  private val main = Handler(Looper.getMainLooper())
  private val log = PlatformModule.log
  private val session = ScanSession(
    post = { main.post(it) },
    later = { delayMs, block -> main.postDelayed(block, delayMs) },
    release = ::release,
    onScanned = { onScanned(mapOf("text" to it)) },
    onOtherQr = { onOtherQr(Unit) },
    onCameraFailed = { onCameraFailed(Unit) },
    log = log,
  )
  private var isBegun = false

  /** What gives back each thing that was taken, noted before it is taken. */
  private val undo = mutableListOf<() -> Unit>()

  /** The brightness of the frame that is read. Only the analysis thread uses it. */
  private var bytes = ByteArray(0)

  init {
    addView(picture, LayoutParams(MATCH_PARENT, MATCH_PARENT))
  }

  override fun onAttachedToWindow() {
    super.onAttachedToWindow()
    if (isBegun) return
    isBegun = true
    orFail {
      val provider = ProcessCameraProvider.getInstance(context)
      provider.addListener({ if (!session.isOver) orFail { bind(provider.get()) } }, ContextCompat.getMainExecutor(context))
    }
  }

  override fun onDetachedFromWindow() {
    stop()
    super.onDetachedFromWindow()
  }

  fun stop() = session.stop()

  private fun bind(provider: ProcessCameraProvider) {
    val activity = appContext.throwingActivity as LifecycleOwner
    // Without the ratio CameraX would put every 4:3 size before the wide ones, whatever size is asked for.
    fun wide() = ResolutionSelector.Builder().setAspectRatioStrategy(AspectRatioStrategy.RATIO_16_9_FALLBACK_AUTO_STRATEGY)
    val preview = Preview.Builder().setResolutionSelector(wide().build()).build()
    // The default of 640x480 leaves about one pixel for a square of the QR.
    val size = ResolutionStrategy(Size(1920, 1080), ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER)
    val analysis = ImageAnalysis.Builder()
      .setResolutionSelector(wide().setResolutionStrategy(size).build())
      .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
      .build()

    val analysisThread = Executors.newSingleThreadExecutor()
    undo += analysisThread::shutdown
    preview.surfaceProvider = picture.surfaceProvider
    analysis.setAnalyzer(analysisThread, ::read)

    val inFront = LifecycleEventObserver { _, event ->
      if (event == Lifecycle.Event.ON_START) session.inFront(true)
      if (event == Lifecycle.Event.ON_STOP) session.inFront(false)
    }
    undo += { activity.lifecycle.removeObserver(inFront) }
    activity.lifecycle.addObserver(inFront)

    undo += {
      analysis.clearAnalyzer()
      provider.unbind(preview, analysis)
    }
    val states = provider.bindToLifecycle(activity, CameraSelector.DEFAULT_BACK_CAMERA, preview, analysis).cameraInfo.cameraState
    // The state is the camera's and not this bind's: the one that is there already may be the error of an earlier scan.
    // For the same reason it is not observed with the activity, which would hear the last one again on its return.
    var isNew = false
    val observer = Observer<CameraState> { if (isNew) session.cameraState(it.type, it.error?.type) }
    undo += { states.removeObserver(observer) }
    states.observeForever(observer)
    isNew = true
  }

  /** On the analysis thread. A throw out of here would end the app. */
  private fun read(image: ImageProxy) = image.use {
    try {
      val plane = it.planes[0]
      val buffer = plane.buffer
      if (bytes.size != buffer.remaining()) bytes = ByteArray(buffer.remaining())
      buffer.get(bytes)
      session.frame(LumaFrame(bytes, it.width, it.height, plane.rowStride))
    } catch (e: Exception) {
      main.post { fail(e) }
      Unit
    }
  }

  private inline fun orFail(step: () -> Unit) {
    try {
      step()
    } catch (e: Exception) {
      fail(e)
    }
  }

  private fun fail(e: Exception) {
    if (session.isOver) return
    log("camera: ${e.javaClass.simpleName}")
    session.cameraFailed()
  }

  /** The last thing taken goes first. One that cannot be given back does not keep the others, or the event after them. */
  private fun release() {
    for (step in undo.asReversed()) {
      try {
        step()
      } catch (e: Exception) {
        log("camera: ${e.javaClass.simpleName}")
      }
    }
  }
}

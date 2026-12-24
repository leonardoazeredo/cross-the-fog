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
 * a stopped view stays stopped, and the screen mounts another one to scan again. No test reaches this class, so what can
 * be decided without a camera belongs there.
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
  private val session = ScanSession(
    post = { main.post(it) },
    later = { delayMs, block -> main.postDelayed(block, delayMs) },
    onScanned = { onScanned(mapOf("text" to it)) },
    onOtherQr = { onOtherQr(Unit) },
    onCameraFailed = { onCameraFailed(Unit) },
    log = PlatformModule.log,
  )

  /** The brightness of the frame that is read. Only the analysis thread uses it. */
  private var bytes = ByteArray(0)

  init {
    addView(picture, LayoutParams(MATCH_PARENT, MATCH_PARENT))
  }

  override fun onAttachedToWindow() {
    super.onAttachedToWindow()
    session.step {
      val activity = appContext.throwingActivity as LifecycleOwner
      val inFront = LifecycleEventObserver { _, event ->
        if (event == Lifecycle.Event.ON_START) session.inFront(true)
        if (event == Lifecycle.Event.ON_STOP) session.inFront(false)
      }
      session.willTake { activity.lifecycle.removeObserver(inFront) }
      activity.lifecycle.addObserver(inFront)

      val provider = ProcessCameraProvider.getInstance(context)
      provider.addListener({ session.step { bind(activity, provider.get()) } }, ContextCompat.getMainExecutor(context))
    }
  }

  override fun onDetachedFromWindow() {
    stop()
    super.onDetachedFromWindow()
  }

  fun stop() = session.stop()

  private fun bind(activity: LifecycleOwner, provider: ProcessCameraProvider) {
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
    session.willTake(analysisThread::shutdown)
    preview.surfaceProvider = picture.surfaceProvider
    analysis.setAnalyzer(analysisThread, ::read)

    session.willTake {
      analysis.clearAnalyzer()
      provider.unbind(preview, analysis)
    }
    val states = provider.bindToLifecycle(activity, CameraSelector.DEFAULT_BACK_CAMERA, preview, analysis).cameraInfo.cameraState
    session.hearStates { hear ->
      val observer = Observer<CameraState>(hear)
      session.willTake { states.removeObserver(observer) }
      // Not with the activity, which would hear the last state again on its return, as a new one.
      states.observeForever(observer)
    }
  }

  private fun read(image: ImageProxy) = image.use {
    session.frame {
      val plane = it.planes[0]
      val buffer = plane.buffer
      if (bytes.size != buffer.remaining()) bytes = ByteArray(buffer.remaining())
      buffer.get(bytes)
      LumaFrame(bytes, it.width, it.height, plane.rowStride)
    }
  }
}

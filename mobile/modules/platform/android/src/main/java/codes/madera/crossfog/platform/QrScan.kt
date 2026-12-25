package codes.madera.crossfog.platform

import codes.madera.crossfog.link.QrPayload
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.ReaderException
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader

/** The brightness (Y) plane of a camera image. The last row may end at the image's width, before the padding. */
internal class LumaFrame(val bytes: ByteArray, val width: Int, val height: Int, val rowStride: Int) {
  /** False also for a buffer that is too short, which would otherwise be read past its end. */
  val isWhole: Boolean
    get() = width > 0 && height > 0 && rowStride >= width && bytes.size >= rowStride.toLong() * (height - 1) + width
}

/**
 * The text of a QR in [frame], or null when there is none to read. It may be anybody's QR, a Wi-Fi password say, so
 * nothing but [QrScan] sees it. Throws what ZXing throws by mistake.
 */
internal fun readQr(frame: LumaFrame): String? {
  if (!frame.isWhole) return null
  // The stride as the data's width and the image as the crop: with the image's width for both, padded rows come out skewed.
  val image = PlanarYUVLuminanceSource(frame.bytes, frame.rowStride, frame.height, 0, 0, frame.width, frame.height, false)
  return try {
    QRCodeReader().decode(BinaryBitmap(HybridBinarizer(image)), mapOf(DecodeHintType.TRY_HARDER to true)).text
  } catch (e: ReaderException) {
    null
  }
}

/**
 * One scan: the first pairing code among its frames goes to [onCode], once, and ends it. Any other QR is told by
 * [onOther], at most once and without its text. After [stop] has returned neither is called, also when a frame was
 * being read.
 *
 * Both are called under this scan's monitor, on the thread of [frame], so [stop] waits for one that runs: neither may
 * wait for the thread that stops the scan. One that throws is called again for a later frame.
 *
 * @param log gets the class of what the reader or a callback threw, at most once, and nothing of what was read.
 */
internal class QrScan(
  private val onCode: (String) -> Unit,
  private val onOther: () -> Unit,
  private val log: (String) -> Unit,
  private val read: (LumaFrame) -> String? = ::readQr,
) {
  /** For a caller that hands the code to another thread: a [stop] can come before that thread has it. */
  @Volatile
  var stopped = false
    private set
  private var found = false
  private var otherTold = false
  private var failureLogged = false

  fun frame(frame: LumaFrame) {
    if (synchronized(this) { stopped || found }) return
    // Not under the monitor, or a stop would wait for the whole decode.
    val text = try {
      read(frame) ?: return
    } catch (t: Throwable) {
      return noteFailure(t)
    }
    val isOurs = QrPayload.parse(text) != null
    synchronized(this) {
      if (stopped || found) return
      try {
        if (isOurs) {
          found = true
          onCode(text)
        } else if (!otherTold) {
          otherTold = true
          onOther()
        }
      } catch (t: Throwable) {
        // Not reported after all, so the next frame reports it.
        if (isOurs) found = false else otherTold = false
        noteFailure(t)
      }
    }
  }

  @Synchronized
  fun stop() {
    stopped = true
  }

  @Synchronized
  private fun noteFailure(t: Throwable) {
    if (stopped || failureLogged) return
    failureLogged = true
    log("qr: ${t.javaClass.simpleName}")
  }
}

package codes.madera.crossfog.watch.link

import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
import kotlin.math.sqrt

/**
 * The squares of a QR code. A class of its own that says nothing of them in its `toString`, as ZXing's `BitMatrix`
 * prints the whole code in there.
 */
internal class QrGrid private constructor(
    val size: Int,
    private val black: BooleanArray,
) {
    fun isBlack(
        x: Int,
        y: Int,
    ) = black[y * size + x]

    companion object {
        /** With the least error correction, which gives the fewest and so the largest squares. */
        fun of(text: String): QrGrid {
            val hints = mapOf(EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.L, EncodeHintType.MARGIN to 0)
            // No size asked for: one cell for each square.
            val matrix = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, 0, 0, hints)
            return QrGrid(matrix.width, BooleanArray(matrix.width * matrix.height) { matrix[it % matrix.width, it / matrix.width] })
        }
    }
}

/**
 * Where a code of [modules] squares a side goes on a screen, in whole pixels, since a square that ends inside a pixel is
 * smeared. As large as a round screen allows with the white border that a scanner needs.
 */
internal class QrPlace(
    width: Int,
    height: Int,
    modules: Int,
) {
    /** The side of one square. */
    val module = (minOf(width, height) / sqrt(2.0) / (modules + 2 * BORDER)).toInt()
    val left = (width - modules * module) / 2
    val top = (height - modules * module) / 2

    // The border's ends: nothing may be drawn between these two.
    val borderTop = top - BORDER * module
    val borderBottom = top + (modules + BORDER) * module

    companion object {
        /** In squares, as the QR standard asks. */
        const val BORDER = 4
    }
}

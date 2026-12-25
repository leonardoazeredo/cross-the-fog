package codes.madera.crossfog.watch.link

import com.google.zxing.qrcode.decoder.Decoder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.hypot

/** A made-up text all through, and none that a failure prints: what is on the screen would be a pairing code. */
class PairingQrTest {
    private fun payload(hint: String) = "crossfog:1:" + "A".repeat(43) + ":" + "b".repeat(22) + ":" + hint

    /** The shortest and the longest there are. */
    private val payloads = listOf(payload("rfcomm") to 84, payload("tcp:255.255.255.255:65535") to 103)

    @Test
    fun aCodeReadsBackWithTheFewestSquares() {
        for ((text, length) in payloads) {
            assertEquals(length, text.length)
            val grid = QrGrid.of(text)
            assertEquals(37, grid.size)
            val read = Decoder().decode(Array(grid.size) { y -> BooleanArray(grid.size) { x -> grid.isBlack(x, y) } })
            assertTrue("it reads as something else", read.text == text)
            assertEquals("L", read.ecLevel)
        }
    }

    @Test
    fun aGridDoesNotPrintItsSquares() {
        val printed = QrGrid.of(payload("rfcomm")).toString()
        assertFalse("it prints them", 'X' in printed || '\n' in printed)
    }

    @Test
    fun theSquaresAreSixPixelsOnTheSmallWatchAndSevenOnTheLarge() {
        assertEquals(6, QrPlace(384, 384, 37).module)
        assertEquals(7, QrPlace(450, 450, 37).module)
        assertEquals("the shorter side counts", 6, QrPlace(450, 384, 37).module)
    }

    @Test
    fun theWhiteBorderIsFourSquaresWide() {
        val place = QrPlace(384, 384, 37)
        assertEquals(4 * place.module, place.top - place.borderTop)
        assertEquals(4 * place.module, place.borderBottom - (place.top + 37 * place.module))
    }

    /** With its white border, on every round watch there may be, to the pixel that whole pixels cost. */
    @Test
    fun theCodeAndItsBorderAreInsideTheCircle() {
        for (side in 300..520) {
            val place = QrPlace(side, side, 37)
            val end = place.left + (37 + QrPlace.BORDER) * place.module
            val start = place.left - QrPlace.BORDER * place.module
            assertEquals(listOf(start, end), listOf(place.borderTop, place.borderBottom))
            assertTrue("off the middle at $side", side - end - start in 0..1)
            val middle = side / 2.0
            assertTrue("outside at $side", hypot(middle - start, middle - start) < middle + 1)
            assertTrue("a larger one fits at $side", hypot(1.0, 1.0) * (37 + 2 * QrPlace.BORDER) * (place.module + 1) > side)
        }
    }
}

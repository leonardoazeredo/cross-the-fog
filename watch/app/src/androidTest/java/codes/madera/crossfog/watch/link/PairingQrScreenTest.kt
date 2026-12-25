package codes.madera.crossfog.watch.link

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PixelMap
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.test.DeviceConfigurationOverride
import androidx.compose.ui.test.FontScale
import androidx.compose.ui.test.Locales
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.then
import androidx.compose.ui.text.intl.LocaleList
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import codes.madera.crossfog.watch.R
import codes.madera.crossfog.watch.presentation.design.theme.GlanceMapTheme
import com.google.zxing.BinaryBitmap
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.math.hypot

/**
 * The code on the screen and the lines beside it, by their pixels. The text in it is made up and as long as one can be,
 * and no failure prints it: in the app it is a pairing code. No picture is stored.
 */
@RunWith(AndroidJUnit4::class)
class PairingQrScreenTest {
    @get:Rule
    val compose = createComposeRule()

    private val payload = "crossfog:1:" + "A".repeat(43) + ":" + "b".repeat(22) + ":tcp:255.255.255.255:65535"
    private var code by mutableStateOf(PairingCode(payload))
    private var language by mutableStateOf("en")
    private var fontScale by mutableStateOf(1f)
    private var notice by mutableStateOf<PairingNotice?>(null)

    private fun draw() {
        compose.setContent {
            DeviceConfigurationOverride(
                DeviceConfigurationOverride.Locales(LocaleList(language)) then DeviceConfigurationOverride.FontScale(fontScale),
            ) {
                GlanceMapTheme { PairingContent(PairingState.Showing(code, notice), {}, {}, {}) }
            }
        }
    }

    private fun pixels(): PixelMap {
        compose.waitForIdle()
        return compose.onRoot().captureToImage().toPixelMap()
    }

    private val grid = QrGrid.of(payload)

    private fun PixelMap.place() = QrPlace(width, height, grid.size)

    /** What is not white above the code's border, or below it. */
    private fun PixelMap.ink(above: Boolean): List<Pair<Int, Int>> {
        val rows = if (above) 0 until place().borderTop else place().borderBottom until height
        return rows.flatMap { y -> (0 until width).filter { x -> this[x, y] != Color.White }.map { x -> x to y } }
    }

    @Test
    fun thePictureReadsBack() {
        draw()
        assertReads(payload)
        val another = payload.replace('b', 'c')
        code = PairingCode(another)
        assertReads(another)
    }

    private fun assertReads(text: String) {
        val map = pixels()
        val colors = IntArray(map.width * map.height) { i -> if (map[i % map.width, i / map.width] == Color.Black) 0 else 0xFFFFFF }
        val picture = BinaryBitmap(HybridBinarizer(RGBLuminanceSource(map.width, map.height, colors)))
        assertTrue("it reads as something else", QRCodeReader().decode(picture).text == text)
    }

    /** No pixel between black and white, and none out of its square, with everything on the screen that there can be. */
    @Test
    fun everySquareIsWholePixelsWithAWhiteBorder() {
        draw()
        for (it in listOf(null) + PairingNotice.entries) {
            for (scale in FONT_SCALES) {
                notice = it
                fontScale = scale
                val map = pixels()
                val place = map.place()
                var wrong = 0
                for (y in place.borderTop until place.borderBottom) {
                    for (x in place.borderTop + place.left - place.top until place.borderBottom + place.left - place.top) {
                        val column = Math.floorDiv(x - place.left, place.module)
                        val row = Math.floorDiv(y - place.top, place.module)
                        val black = column in 0 until grid.size && row in 0 until grid.size && grid.isBlack(column, row)
                        if (map[x, y] != if (black) Color.Black else Color.White) wrong++
                    }
                }
                assertEquals("pixels that are not as they should be, $it at $scale", 0, wrong)
            }
        }
    }

    /** A line that is too long is cut by the screen's round edge, which no overflow says. */
    @Test
    fun theLinesAreInsideTheCircleInEveryLanguageAtEveryFontSize() {
        draw()
        for (tag in LANGUAGES) {
            for (it in listOf(null) + PairingNotice.entries) {
                language = tag
                notice = it
                fontScale = 1f
                val map = pixels()
                for (above in if (it == null) listOf(true) else listOf(true, false)) {
                    val ink = map.ink(above)
                    val where = "$tag, $it, ${if (above) "above" else "below"}"
                    assertTrue("no line: $where", ink.isNotEmpty())
                    val middle = map.width / 2.0
                    val far = ink.maxOf { (x, y) -> hypot(x + 0.5 - middle, y + 0.5 - middle) }
                    assertTrue("out of the circle by ${far - middle}: $where", far < middle)
                    fontScale = LARGEST_FONT
                    assertEquals("it grows with the font: $where", ink, pixels().ink(above))
                    fontScale = 1f
                }
            }
        }
    }

    /** Any accessibility service can read what is said here. */
    @Test
    fun nothingButAFixedNameIsSaidOfTheCode() {
        draw()
        notice = PairingNotice.WRONG_CODE
        compose.waitForIdle()

        fun all(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::all)
        for (merged in listOf(true, false)) {
            val nodes = all(compose.onRoot(useUnmergedTree = !merged).fetchSemanticsNode())
            val said = nodes.flatMap { node -> node.config.map { "${it.key.name}: ${it.value}" } }
            assertTrue("nothing is said", said.any { NAME in it })
            assertFalse("it says the code", said.any { "crossfog" in it || "AAAA" in it || "bbbb" in it })
        }
        val keys =
            compose
                .onNodeWithContentDescription(NAME)
                .fetchSemanticsNode()
                .config
                .map { it.key.name }
        assertEquals(listOf("ContentDescription"), keys)
    }

    private companion object {
        val NAME: String = InstrumentationRegistry.getInstrumentation().targetContext.getString(R.string.pairing_qr_description)
        val LANGUAGES = listOf("en", "de", "es", "fr", "it", "pl")
        const val LARGEST_FONT = 1.6f
        val FONT_SCALES = listOf(0.9f, 1f, LARGEST_FONT)
    }
}

package codes.madera.crossfog.watch.presentation.features.maps

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class GpxInspectionColumnFitTest {
    private val weights = listOf(1f, 1f, 1f)

    @Test
    fun textThatFitsKeepsTheWeightedColumns() {
        val fit =
            fitColumns(
                available = 300f,
                weights = listOf(2f, 1f, 1f),
                gap = 6f,
                columnWidths = { listOf(150f, 75f, 40f) },
                spanWidth = { 225f },
            )

        assertEquals(ColumnFit(1f, listOf(150f, 75f, 75f)), fit)
    }

    @Test
    fun theWeightedColumnsAreRoundedToWholePixelsAsRowRoundsThem() {
        // Thirds of 100 round down and thirds of 101 round up; the first column takes up the difference.
        val expected = mapOf(100f to listOf(34f, 33f, 33f), 101f to listOf(33f, 34f, 34f))
        for ((available, widths) in expected) {
            val fit =
                fitColumns(
                    available = available,
                    weights = weights,
                    gap = 6f,
                    columnWidths = { listOf(10f, 10f, 10f) },
                    spanWidth = { 20f },
                )

            assertEquals(ColumnFit(1f, widths), fit)
        }
    }

    @Test
    fun aRemainderOfTwoPixelsIsSpreadOnePixelAColumnAsRowSpreadsIt() {
        // Quarters of 102 round up to 2 px too many, fifths of it down to 2 px too few.
        val expected = mapOf(4 to listOf(25f, 25f, 26f, 26f), 5 to listOf(21f, 21f, 20f, 20f, 20f))
        for ((columns, widths) in expected) {
            val fit =
                fitColumns(
                    available = 102f,
                    weights = List(columns) { 1f },
                    gap = 6f,
                    columnWidths = { List(columns) { 10f } },
                    spanWidth = { 20f },
                )

            assertEquals(ColumnFit(1f, widths), fit)
        }
    }

    @Test
    fun oneWideColumnTakesSpaceFromTheOthersWithoutShrinkingText() {
        val fit =
            fitColumns(
                available = 300f,
                weights = weights,
                gap = 6f,
                columnWidths = { listOf(60f, 60f, 140f) },
                spanWidth = { 80f },
            )

        assertEquals(1f, fit.textScale)
        assertEquals(listOf(73f, 73f, 153f), fit.widths)
    }

    @Test
    fun textShrinksOnlyAsFarAsTheRowNeeds() {
        val fit =
            fitColumns(
                available = 300f,
                weights = weights,
                gap = 0f,
                columnWidths = { scale -> List(3) { 110f * scale } },
                spanWidth = { 0f },
            )

        assertEquals(0.9f, fit.textScale, 0.001f)
        assertTrue(fit.widths.all { it >= 99f })
        assertTrue(fit.widths.sum() <= 300f)
    }

    @Test
    fun textShrinksInStepsOfOneTwentiethOfItsSize() {
        // Three such texts fit 300 px from scales of 0.962 and 0.932 down.
        val expected = mapOf(104f to 0.95f, 107.3f to 0.9f)
        for ((width, textScale) in expected) {
            val fit =
                fitColumns(
                    available = 300f,
                    weights = weights,
                    gap = 0f,
                    columnWidths = { scale -> List(3) { width * scale } },
                    spanWidth = { 0f },
                )

            assertEquals(textScale, fit.textScale, 0.001f)
        }
    }

    @Test
    fun theSpannedHeaderWidensTheFirstTwoColumns() {
        val fit =
            fitColumns(
                available = 300f,
                weights = weights,
                gap = 0f,
                columnWidths = { listOf(20f, 30f, 40f) },
                spanWidth = { 210f },
            )

        assertTrue(fit.widths[0] + fit.widths[1] >= 210f)
        assertTrue(fit.widths.sum() <= 300f)
    }

    // Every width is floored to a pixel, at densities whose 3 dp gap is not a whole number of pixels.
    @Test
    fun flooringTheColumnsLeavesEveryTextAndTheSpannedHeaderTheirWidth() {
        val densities = listOf(1.75f, 2f, 2.125f, 2.25f, 2.625f)
        val texts = listOf(61.3f, 35.7f, 48.2f, 52.9f)
        for (density in densities) {
            // Up to a span that fills the row, where no spare width makes up for the flooring.
            for (step in 0..350) {
                val span = 90f + step * 0.37f
                val fit =
                    fitColumns(
                        available = 300f,
                        weights = List(texts.size) { 1f },
                        gap = 3f * density,
                        columnWidths = { scale -> texts.map { it * scale } },
                        spanWidth = { scale -> span * scale },
                    )

                val message = "density $density, span $span: $fit"
                assertTrue(message, fit.widths[0] + fit.widths[1] >= span * fit.textScale)
                assertTrue(message, texts.indices.all { fit.widths[it] >= texts[it] * fit.textScale })
                assertTrue(message, fit.widths.sum() <= 300f)
            }
        }
    }

    @Test
    fun textTooWideForTheSmallestScaleStopsThereAndSharesTheWidth() {
        val texts = listOf(100f, 200f, 300f)

        val fit =
            fitColumns(
                available = 200f,
                weights = weights,
                gap = 0f,
                columnWidths = { scale -> texts.map { it * scale } },
                spanWidth = { 0f },
            )

        assertEquals(0.5f, fit.textScale, 0.001f)
        assertEquals(listOf(33f, 66f, 100f), fit.widths)
        assertTrue(fit.widths.indices.all { fit.widths[it] < texts[it] * fit.textScale })
    }
}

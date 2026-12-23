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
}

package codes.madera.crossfog.watch.presentation.features.gpx

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * A waiting walk follows its GPX only if the view model and its rename step write and delete files
 * through the entries object, and no test can build the view model. So the source is read: each such
 * repository call must sit inside `renaming` or `deleting`.
 */
class WalkEntriesCallSitesTest {
    private val sources =
        listOf("GpxViewModel.kt", "GpxRenameStep.kt")
            .map { File("src/main/java/codes/madera/crossfog/watch/presentation/features/gpx/$it") }

    @Test
    fun everyFileWriteAndDeleteGoesThroughTheWaitingWalks() {
        sources.forEach { assertTrue("run from the app module: ${it.absolutePath}", it.isFile) }
        val text = sources.joinToString("\n") { it.readText() }
        val held = calls(text, "unqueuedWalks.renaming(") + calls(text, "unqueuedWalks.deleting(")
        listOf("gpxRepository.saveGpx", "gpxRepository.deleteGpxFile(").forEach { call ->
            val found = Regex(Regex.escape(call)).findAll(text).map { it.range.first }.toList()
            assertTrue("no $call was found", found.isNotEmpty())
            assertEquals("$call outside the waiting walks", emptyList<Int>(), found.filterNot { at -> held.any { at in it } })
        }
    }

    /** Where each call that starts with [opening] begins and ends, its trailing lambda included. */
    private fun calls(
        text: String,
        opening: String,
    ): List<IntRange> =
        Regex(Regex.escape(opening))
            .findAll(text)
            .map { match ->
                var end = closing(text, match.range.last)
                val next = (end + 1 until text.length).firstOrNull { !text[it].isWhitespace() }
                if (next != null && text[next] == '{') end = closing(text, next)
                match.range.first..end
            }.toList()

    private fun closing(
        text: String,
        open: Int,
    ): Int {
        val close = if (text[open] == '(') ')' else '}'
        var depth = 0
        for (at in open until text.length) {
            if (text[at] == text[open]) depth++
            if (text[at] == close && --depth == 0) return at
        }
        error("unbalanced source")
    }
}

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
        CALLS.forEach { call ->
            assertTrue("no $call was found", call.findAll(text).any())
            assertEquals("$call outside the waiting walks", emptyList<Int>(), outside(text, call))
        }
    }

    @Test
    fun aCallSplitOverTwoLinesIsFound() {
        val split = "gpxRepository\n    .saveGpx(name, gpx)\ngpxRepository\n    .deleteGpxFile(path)"
        CALLS.forEach { assertEquals(1, outside(split, it).size) }
        CALLS.forEach { assertEquals(emptyList<Int>(), outside("unqueuedWalks.deleting(file) {\n$split\n}", it)) }
    }

    @Test
    fun theRetryIsStartedAtTheAppsStartAndAfterASave() {
        val app = File("src/main/java/codes/madera/crossfog/watch/GlanceMapWearApp.kt").readText()
        assertTrue(Regex("""applicationScope\.launch\s*\{\s*container\.retryUnqueuedWalks\(\)""").containsMatchIn(app))
        val container = File("src/main/java/codes/madera/crossfog/watch/AppContainer.kt").readText()
        val saved = calls(container, "onRecordingSaved = {", '{')
        assertEquals(1, saved.size)
        val retry = Regex("""coroutineScope\.launch\s*\{\s*retryUnqueuedWalks\(\)""")
        assertTrue(retry.containsMatchIn(container.substring(saved.single())))
    }

    /** Where [call] starts outside every `renaming` and `deleting`. */
    private fun outside(
        text: String,
        call: Regex,
    ): List<Int> {
        val held = calls(text, "unqueuedWalks.renaming(") + calls(text, "unqueuedWalks.deleting(")
        val starts = call.findAll(text).map { it.range.first }
        return starts.filterNot { at -> held.any { at in it } }.toList()
    }

    /** Where each call that starts with [opening] begins and ends, its trailing lambda included. */
    private fun calls(
        text: String,
        opening: String,
        bracket: Char = '(',
    ): List<IntRange> =
        Regex(Regex.escape(opening))
            .findAll(text)
            .map { match ->
                var end = closing(text, match.range.first + opening.lastIndexOf(bracket))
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

    private companion object {
        val CALLS =
            listOf(
                Regex("""gpxRepository\s*\.\s*saveGpx"""),
                Regex("""gpxRepository\s*\.\s*deleteGpxFile\s*\("""),
            )
    }
}

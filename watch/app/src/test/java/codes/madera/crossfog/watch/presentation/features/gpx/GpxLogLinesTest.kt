package codes.madera.crossfog.watch.presentation.features.gpx

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * The GPX screen's and view model's log lines are built where they are logged, in code no test can
 * run here. So the source is read: each `DebugTelemetry.log` call must hold its message as a literal,
 * join nothing but literals to it with `+`, and put no name alone in a template unless it is listed
 * here. A longer template is judged by the names in it, up to its first closing brace.
 */
class GpxLogLinesTest {
    // What a string template takes in, braces or not.
    private val template = Regex("""\$\{[^}]*|\$\w+""")

    // A value alone says nothing of what it prints, so each one is allowed by name.
    private val bare = Regex("""\$\{?\s*(\w+)\s*""")
    private val harmless =
        setOf(
            "autoStartRecordingWithGuidance",
            "elapsedMs",
            "nowActive",
            "recordingActiveOrSaving",
            "recoveredCount",
            "reloadId",
            "sameGpx",
        )
    private val joinedValue = Regex("""\+\s*[^"\s].*""")

    // An error goes in by class only. `listMode.name` is the name of an enum constant.
    private val private =
        Regex(
            """(?i)title|fileName|path\b|(?<!listMode)\.name\b|(?<!pro)file\b|latitude|longitude|latLong|""" +
                """location|trackId|message|(\berror\b|exceptionOrNull\(\))(?!\??\.javaClass)""",
        )

    @Test
    fun noLineTakesATitleAFileNameAPathAPositionOrAnErrorsMessage() {
        val found = mutableListOf<String>()
        listOf("GpxViewModel.kt" to 5, "GpxScreen.kt" to 2).forEach { (name, atLeast) ->
            val file = File("src/main/java/codes/madera/crossfog/watch/presentation/features/gpx/$name")
            assertTrue("run from the app module: ${file.absolutePath}", file.isFile)
            val source = file.readText()
            // A direct Log call would pass this test by.
            assertFalse("$name imports android.util.Log", "android.util.Log" in source)
            val calls = arguments(source, "DebugTelemetry.log(")
            assertTrue("$name: too few calls were found: ${calls.size}", calls.size >= atLeast)
            calls.forEach { call ->
                // A message built somewhere else would not be read here.
                val message = call.substringAfter(',', "").trimStart()
                assertTrue("$name: not a literal message: $call", message.startsWith('"'))
                val taken = template.findAll(call).map { it.value }.filter(::isNotAllowed)
                (taken + joinedValue.findAll(call).map { it.value })
                    .forEach { found += "$name: ${it.replace(Regex("\\s+"), " ")}" }
            }
        }
        assertEquals(emptyList<String>(), found)
    }

    private fun isNotAllowed(taken: String): Boolean {
        val alone = bare.matchEntire(taken)?.groupValues?.get(1)
        return (alone != null && alone !in harmless) || private.containsMatchIn(taken)
    }

    /** What stands between the parentheses of each call that starts with [opening]. */
    private fun arguments(
        source: String,
        opening: String,
    ): List<String> =
        Regex(Regex.escape(opening))
            .findAll(source)
            .map { match ->
                var depth = 1
                var end = match.range.last
                while (depth > 0) {
                    when (source[++end]) {
                        '(' -> depth++
                        ')' -> depth--
                    }
                }
                source.substring(match.range.last + 1, end)
            }.toList()
}

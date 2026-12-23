package codes.madera.crossfog.watch.presentation.features.navigate

import android.content.res.Configuration
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.text.TextLayoutResult
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import codes.madera.crossfog.watch.R
import codes.madera.crossfog.watch.presentation.design.theme.GlanceMapTheme
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.Locale

@RunWith(AndroidJUnit4::class)
class RecordingStatusMessageUiTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    fun theWholeNotReadyMessageShowsInEveryLanguage() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val message = mutableStateOf("")
        compose.setContent { GlanceMapTheme { RecordingStatusMessageChip(message.value) } }
        var english = ""
        listOf("en", "de", "es", "fr", "it", "pl").forEach { tag ->
            val configuration = Configuration(context.resources.configuration).apply { setLocale(Locale.forLanguageTag(tag)) }
            val text = context.createConfigurationContext(configuration).getString(R.string.recording_rec_saved_not_queued)
            if (tag == "en") english = text
            // A missing translation would fall back to the English text and pass.
            if (tag != "en") assertNotEquals("not translated: $tag", english, text)
            compose.runOnUiThread { message.value = text }
            val layouts = mutableListOf<TextLayoutResult>()
            compose
                .onNodeWithText(text)
                .fetchSemanticsNode()
                .config[SemanticsActions.GetTextLayoutResult]
                .action
                ?.invoke(layouts)
            assertFalse("cut off in $tag", layouts.single().hasVisualOverflow)
        }
    }
}

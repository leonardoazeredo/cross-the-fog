package codes.madera.crossfog.watch.link

import android.Manifest
import android.content.Context
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.util.Log
import android.view.KeyEvent
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import codes.madera.crossfog.watch.GlanceMapWearApp
import codes.madera.crossfog.watch.presentation.MainActivity
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID

/**
 * What the real app does as it is opened and left, paired with a phone that does not exist. Skipped on a watch that is
 * paired, whose pin and key it would replace.
 */
@RunWith(AndroidJUnit4::class)
class WatchHandOffInTheAppTest {
    private val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
    private val container = (context.applicationContext as GlanceMapWearApp).container
    private val handOff get() = container.watchHandOff
    private val pins get() = container.watchLink.pins
    private val began = "test ${UUID.randomUUID()}"
    private var isPairedHere = false
    private lateinit var scenario: ActivityScenario<MainActivity>

    @Before
    fun openThePairedApp() {
        for (permission in listOf(Manifest.permission.ACCESS_COARSE_LOCATION, Manifest.permission.ACCESS_FINE_LOCATION)) {
            automation.grantRuntimePermission(context.packageName, permission)
        }
        assumeTrue("this watch is paired", pins.get() == null && !WatchKeystoreIdentity.exists())
        isPairedHere = true
        WatchKeystoreIdentity.loadOrCreate()
        pins.put(ByteArray(32) { 1 })
        // The wait after an attempt of a test before this one.
        handOff.forgetPhone()
        Log.w(TAG, began)
        shell("input keyevent ${KeyEvent.KEYCODE_WAKEUP}")
        scenario = ActivityScenario.launch(MainActivity::class.java)
    }

    @After
    fun cleanUp() {
        if (!isPairedHere) return
        try {
            if (::scenario.isInitialized) scenario.close()
            handOff.stop()
            eventually("end of the attempt", LINE_MS) { handOff.look.value == null }
        } finally {
            try {
                pins.clear()
            } finally {
                WatchKeystoreIdentity.delete()
            }
        }
    }

    private fun shell(command: String) =
        ParcelFileDescriptor.AutoCloseInputStream(automation.executeShellCommand(command)).use { it.readBytes().decodeToString() }

    private fun lines() =
        shell("logcat -d -v raw -s $TAG")
            .lines()
            .dropWhile { it != began }
            .filter { it.startsWith("hand-off: ") }

    private fun eventually(
        what: String,
        limitMs: Long,
        condition: () -> Boolean,
    ) {
        val end = SystemClock.elapsedRealtime() + limitMs
        while (!condition()) {
            assertTrue("no $what", SystemClock.elapsedRealtime() < end)
            SystemClock.sleep(100)
        }
    }

    /** It begins only once the recorder has said that no walk is being recorded. */
    @Test
    fun openingTheAppLooksForThePhoneAndLeavingItEndsThat() {
        eventually("look for the phone", LINE_MS) { handOff.look.value != null }
        assertEquals(false, container.appInFront.mayBeRecording())
        scenario.moveToState(Lifecycle.State.CREATED)
        eventually("line", LINE_MS) { lines().isNotEmpty() }
        assertEquals(listOf("hand-off: left"), lines())
        assertEquals(null, handOff.look.value)
    }

    /** With Wi-Fi and without. The screen may go dark meanwhile, which can stop the activity. */
    @Test
    fun aTryThatFindsNobodyEndsWithOneLine() {
        eventually("line", WHOLE_TRY_MS) { lines().isNotEmpty() }
        val ends = listOf("no Wi-Fi", "nothing found", "network lost", "left").map { "hand-off: $it" }
        assertTrue("another line", lines().single() in ends)
    }

    private companion object {
        const val TAG = "WatchLink"
        const val LINE_MS = 30_000L
        const val WHOLE_TRY_MS = 240_000L
    }
}

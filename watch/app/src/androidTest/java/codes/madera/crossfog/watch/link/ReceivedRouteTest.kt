package codes.madera.crossfog.watch.link

import android.content.Context
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import codes.madera.crossfog.link.RouteOffer
import codes.madera.crossfog.link.SaveResult
import codes.madera.crossfog.watch.GlanceMapWearApp
import codes.madera.crossfog.watch.presentation.features.gpx.GpxViewModel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/** From the link's store of routes to the list that the app shows, with the app's own parts. */
@RunWith(AndroidJUnit4::class)
class ReceivedRouteTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context: Context = instrumentation.targetContext
    private val container = (context.applicationContext as GlanceMapWearApp).container
    private val repository = container.gpxRepository
    private lateinit var model: GpxViewModel

    @After
    fun cleanUp() {
        for (name in listOf(OLDER, RECEIVED)) runBlocking { File(repository.absolutePathForFileName(name)).delete() }
        val index = context.getSharedPreferences(WatchLinkNames.ROUTES_PREFS, Context.MODE_PRIVATE)
        index.edit().remove(ID).commit()
        instrumentation.runOnMainSync { container.gpxViewModel.loadGpxFiles() }
    }

    private fun awaitInTheList(name: String) {
        val end = SystemClock.elapsedRealtime() + WAIT_MS
        while (model.gpxFiles.value.none { File(it.path).name == name }) {
            assertTrue("the list has no $name", SystemClock.elapsedRealtime() < end)
            SystemClock.sleep(50)
        }
    }

    @Test
    fun aRouteFromThePhoneShowsInAListThatIsOpen() {
        val gpx = track()
        runBlocking { repository.saveGpxFileAtomic(OLDER, gpx.byteInputStream(), {}, gpx.length.toLong()) }
        instrumentation.runOnMainSync { model = container.gpxViewModel.apply { loadGpxFiles() } }
        // Once this one is there the list is read, and only word of the next one has it read again.
        awaitInTheList(OLDER)
        assertEquals(SaveResult.SAVED, container.watchLink.routes.save(RouteOffer(ID, "Route", "2026-12-01T10:00:00Z", gpx)))
        awaitInTheList(RECEIVED)
    }

    private fun track(): String {
        val points = (0..2).joinToString("") { """<trkpt lat="0.00$it" lon="0.00$it"><ele>1</ele></trkpt>""" }
        return """<gpx version="1.1" creator="test"><trk><name>Route</name><trkseg>$points</trkseg></trk></gpx>"""
    }

    private companion object {
        const val WAIT_MS = 30_000L
        const val ID = "44444444-4444-4444-8444-444444444444"
        const val OLDER = "received-route-test.gpx"
        const val RECEIVED = "${WatchLinkNames.ROUTE_FILE_PREFIX}$ID.gpx"
    }
}

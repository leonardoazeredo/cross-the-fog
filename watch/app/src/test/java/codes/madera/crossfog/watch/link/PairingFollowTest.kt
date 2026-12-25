package codes.madera.crossfog.watch.link

import androidx.lifecycle.Lifecycle.Event
import codes.madera.crossfog.watch.presentation.navigation.WatchRoutes
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** What the route and the activity's events do to the pairing. */
class PairingFollowTest {
    @get:Rule val tmp: TemporaryFolder = TemporaryFolder()

    private lateinit var rig: PairingRig

    @Before
    fun before() {
        rig = PairingRig(tmp.newFolder())
    }

    @After
    fun after() = rig.close()

    private fun follow(
        route: String?,
        vararg events: Event,
        changing: Boolean = false,
        finishing: Boolean = false,
    ) = events.forEach { rig.pairing.follow(route, it, changing, finishing) }

    private fun openToCode(): PairingCode {
        follow(WatchRoutes.LINK_PAIRING, Event.ON_CREATE, Event.ON_START, Event.ON_RESUME)
        return rig.awaitCode()
    }

    private fun endWithoutWifi() {
        rig.hasWifi = false
        follow(WatchRoutes.LINK_PAIRING, Event.ON_START)
        rig.awaitState(PairingState.NoWifi)
    }

    private fun assertRunsOn(code: PairingCode) {
        assertSame(code, rig.awaitCode())
        assertEquals(1, rig.count("thread"))
    }

    @Test
    fun theScreenOpensItOnlyOnceTheActivityIsStarted() {
        follow(WatchRoutes.LINK_PAIRING, Event.ON_CREATE)
        assertEquals(PairingState.Idle, rig.state)
        follow(WatchRoutes.LINK_PAIRING, Event.ON_START)
        rig.awaitCode()
    }

    @Test
    fun aPauseAndAResumeChangeNothing() {
        val code = openToCode()
        follow(WatchRoutes.LINK_PAIRING, Event.ON_PAUSE, Event.ON_RESUME)
        assertRunsOn(code)
    }

    /** Whatever is told first, as the route may change while the activity is stopped. */
    @Test
    fun anyOtherRouteLeavesItWithEveryEvent() {
        for (event in listOf(Event.ON_CREATE, Event.ON_START, Event.ON_RESUME, Event.ON_PAUSE)) {
            follow(WatchRoutes.LINK_PAIRING, Event.ON_START)
            rig.awaitCode()
            follow(WatchRoutes.SETTINGS, event)
            assertEquals("$event", PairingState.Idle, rig.state)
            rig.awaitIdle()
        }
    }

    @Test
    fun anotherRouteAlsoTakesAnEndAway() {
        endWithoutWifi()
        follow(WatchRoutes.SETTINGS, Event.ON_START)
        assertEquals(PairingState.Idle, rig.state)
    }

    /** As at the start of a new activity, before its navigation is there. */
    @Test
    fun aRouteThatIsNotKnownYetLeavesNothing() {
        val code = openToCode()
        follow(null, Event.ON_CREATE, Event.ON_START, Event.ON_RESUME, Event.ON_PAUSE)
        assertRunsOn(code)
    }

    @Test
    fun anActivityThatStopsEndsAnAttempt() {
        for (route in listOf(WatchRoutes.LINK_PAIRING, null)) {
            follow(WatchRoutes.LINK_PAIRING, Event.ON_START)
            rig.awaitCode()
            follow(route, Event.ON_STOP)
            assertEquals("$route", PairingState.Idle, rig.state)
            rig.awaitIdle()
        }
    }

    @Test
    fun howItEndedOutlastsAStop() {
        endWithoutWifi()
        follow(WatchRoutes.LINK_PAIRING, Event.ON_STOP, Event.ON_START)
        assertEquals(PairingState.NoWifi, rig.state)
        assertEquals(1, rig.count("thread"))
    }

    @Test
    fun anActivityThatIsReplacedLeavesNothing() {
        val code = openToCode()
        follow(WatchRoutes.LINK_PAIRING, Event.ON_PAUSE, Event.ON_STOP, Event.ON_DESTROY, changing = true)
        follow(null, Event.ON_CREATE, Event.ON_START)
        follow(WatchRoutes.LINK_PAIRING, Event.ON_CREATE, Event.ON_START, Event.ON_RESUME)
        assertRunsOn(code)
    }

    @Test
    fun anActivityThatIsOverTakesAnEndAlong() {
        for (route in listOf(WatchRoutes.LINK_PAIRING, null)) {
            endWithoutWifi()
            follow(route, Event.ON_STOP, Event.ON_DESTROY, finishing = true)
            assertEquals("$route", PairingState.Idle, rig.state)
            rig.awaitIdle()
        }
    }
}

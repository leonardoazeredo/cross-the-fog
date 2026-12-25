package codes.madera.crossfog.watch.link

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/** How long an opening of the app leaves the phone alone. [WatchHandOffTriggerTest] has the waits after one attempt. */
class WatchHandOffWaitTest {
    @get:Rule internal val both = HandOffRule()

    private val rig get() = both.rig
    private val clock get() = rig.clock as ManualClock
    private val attempts get() = rig.count("+net")

    /** Whether the opening led to an attempt, which is over by now. Without an address or a phone it is a miss. */
    private fun openingTries(): Boolean {
        val before = attempts
        rig.handOff.appOpened()
        rig.awaitIdle()
        return attempts == before + 1
    }

    private fun assertWaits(ms: Long) {
        clock.move(ms - 1)
        assertFalse("$ms ms after: a moment too soon", openingTries())
        clock.move(1)
        assertTrue("$ms ms after", openingTries())
    }

    private fun miss() {
        rig.handOff.walkSaved()
        rig.awaitIdle()
    }

    private fun meetThePhone() {
        rig.address = both.phone.address
        val before = rig.count("ready")
        rig.handOff.walkSaved()
        rig.awaitStep("ready", before + 1)
        both.phone.hangUp()
        rig.awaitIdle()
        rig.address = null
    }

    /** Each opening after a wait is the next miss. */
    @Test
    fun theWaitGrowsWithEachMissInARow() {
        assertTrue("none has run", openingTries())
        assertWaits(15_000)
        assertWaits(60_000)
        assertWaits(5 * 60_000)
        assertWaits(5 * 60_000)
    }

    @Test
    fun meetingThePhoneSetsTheCountBack() {
        repeat(3) { miss() }
        meetThePhone()
        assertWaits(60_000)
        assertWaits(15_000)
        assertWaits(60_000)
    }

    @Test
    fun forgettingThePhoneSetsTheCountBack() {
        repeat(3) { miss() }
        rig.handOff.forgetPhone()
        assertTrue("another phone", openingTries())
        assertWaits(15_000)
        assertWaits(60_000)
    }

    @Test
    fun anAttemptWithNoWifiIsAMissLikeTheOthersForTheNextOne() {
        rig.hasWifi = false
        miss()
        rig.hasWifi = true
        assertWaits(5 * 60_000)
        assertWaits(60_000)
        assertWaits(5 * 60_000)
    }

    /** Nobody knows whether Wi-Fi would have come. */
    @Test
    fun aWaitForWifiThatWasCutShortIsNotOneWithNoWifi() {
        rig.hasWifi = false
        rig.at["await"] = {
            rig.at.remove("await")
            clock.move(89_999)
            rig.handOff.left()
        }
        miss()
        assertWaits(15_000)
    }

    @Test
    fun leavingAfterTheWholeWaitForWifiDoesNotShortenTheWaitAfterIt() {
        rig.hasWifi = false
        rig.at["-net"] = {
            rig.at.remove("-net")
            rig.handOff.left()
        }
        miss()
        assertEquals(listOf("hand-off: left"), rig.loggedByHandOff)
        assertWaits(5 * 60_000)
    }

    @Test
    fun aLinkThatCannotBeBuiltIsAskedForAgainAtTheNextOpening() {
        rig.at["link"] = { throw IllegalStateException() }
        assertFalse(openingTries())
        assertEquals(listOf("hand-off: IllegalStateException"), rig.loggedByHandOff)
        rig.at.clear()
        assertTrue(openingTries())
    }

    // Ten openings, one a minute, with no Wi-Fi.

    private var opened = 0
    private val began = mutableListOf<Int>()

    private fun openUntil(
        end: Long,
        start: Long,
        afterEach: () -> Unit,
    ) {
        while (opened < 10 && start + opened * MINUTE < end) {
            clock.move(start + opened * MINUTE - clock.nowMillis())
            opened++
            rig.handOff.appOpened()
            afterEach()
        }
    }

    @Test
    fun tenOpeningsAMinuteApartWithNoWifiGiveTwoAttempts() {
        val start = clock.nowMillis()
        rig.hasWifi = false
        rig.at["await"] = {
            began += opened
            // Those that come while it waits.
            openUntil(clock.nowMillis() + 90_000, start) {}
        }
        openUntil(Long.MAX_VALUE, start, rig::awaitIdle)
        assertEquals(10, opened)
        // The first is over at 1:30, so the wait at 6:30, and the eighth opening comes at 7:00.
        assertEquals(listOf(1, 8), began)
    }

    @Test
    fun tenOpeningsThatEachLeaveAfter15SecondsGiveFourAttempts() {
        val start = clock.nowMillis()
        rig.hasWifi = false
        rig.at["await"] = {
            began += opened
            clock.move(15_000)
            rig.handOff.left()
        }
        openUntil(Long.MAX_VALUE, start) {
            rig.awaitIdle()
            rig.handOff.left()
        }
        assertEquals(10, opened)
        assertEquals(listOf(1, 2, 4, 10), began)
        assertEquals(List(4) { "hand-off: left" }, rig.loggedByHandOff)
    }

    private companion object {
        const val MINUTE = 60_000L
    }
}

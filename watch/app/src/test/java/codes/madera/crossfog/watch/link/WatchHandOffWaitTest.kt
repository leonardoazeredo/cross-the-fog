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

    /** By an opening after the longest wait: a saved walk would set the count back. */
    private fun miss() {
        clock.move(5 * MINUTE)
        assertTrue("a miss", openingTries())
    }

    private fun meetThePhone() {
        rig.address = both.phone.address
        clock.move(5 * MINUTE)
        val before = rig.count("ready")
        rig.handOff.appOpened()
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

    /** It cost little, as long as Android said so before the limit. */
    @Test
    fun aWatchThatIsToldEarlyThatThereIsNoWifiWaitsAsAfterAnyMiss() {
        rig.hasWifi = false
        rig.noWifiAfterMs = 89_999
        miss()
        assertWaits(15_000)
        assertWaits(60_000)
        assertEquals(List(3) { "hand-off: no Wi-Fi" }, rig.loggedByHandOff)
        rig.handOff.walkSaved()
        rig.awaitIdle()
        rig.noWifiAfterMs = 90_000
        assertWaits(15_000)
        assertWaits(5 * MINUTE)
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

    /** It may be paired, so it is tried again, at the same pace as a phone that is not found. */
    @Test
    fun aWatchThatCannotTellWhetherItIsPairedWaitsAsAfterAnyMiss() =
        both.forEach(listOf("the key", "no key", "the pin")) { what ->
            when (what) {
                "the key" -> rig.at["key?"] = { throw IllegalStateException() }
                "no key" -> rig.hasKey = false
                else -> rig.canReadPin = false
            }
            rig.handOff.appOpened()
            rig.awaitIdle()
            val thrown = if (what == "no key") "UnrecoverableKeyException" else "IllegalStateException"
            assertEquals("a line and nothing tried", listOf("hand-off: $thrown"), rig.logged.toList())
            assertEquals(0, attempts + rig.count("load") + rig.count("+wake"))
            rig.at.clear()
            rig.hasKey = true
            rig.canReadPin = true
            assertWaits(15_000)
            assertWaits(60_000)
        }

    @Test
    fun aLinkThatCannotBeBuiltIsAskedForAgainAtTheNextOpening() {
        rig.at["link"] = { throw IllegalStateException() }
        assertFalse(openingTries())
        assertEquals(listOf("hand-off: IllegalStateException"), rig.loggedByHandOff)
        rig.at.clear()
        assertTrue(openingTries())
    }

    // A saved walk and a pairing set the count back too.

    private val kinds = listOf("a walk", "a pairing")

    private fun trigger(kind: String) = if (kind == "a walk") rig.handOff.walkSaved() else rig.handOff.paired()

    /** At the next arrival there and only that. */
    private fun onceAt(
        step: String,
        what: () -> Unit,
    ) {
        rig.at[step] = {
            rig.at.remove(step)
            what()
        }
    }

    /** As when the screen goes dark. */
    private fun leaveInTheNextSearch() = onceAt("next") { rig.handOff.left() }

    @Test
    fun theAttemptOfASavedWalkOrAPairingIsTheFirstMiss() =
        both.forEach(kinds) { kind ->
            repeat(3) { miss() }
            leaveInTheNextSearch()
            trigger(kind)
            rig.awaitIdle()
            assertWaits(15_000)
            assertWaits(60_000)
        }

    @Test
    fun theAttemptThatIsOwedForOneIsTheFirstMiss() =
        both.forEach(kinds) { kind ->
            repeat(3) { miss() }
            rig.handOff.left()
            trigger(kind)
            leaveInTheNextSearch()
            assertTrue("tried at once", openingTries())
            assertWaits(15_000)
            assertWaits(60_000)
        }

    /** The attempt that leaving has cut is counted after the walk was saved, and is not the one that is owed. */
    @Test
    fun theOwedOneIsTheFirstMissAlsoWhenTheOneBeforeWasNotOverYet() =
        both.forEach(kinds) { kind ->
            repeat(3) { miss() }
            leaveInTheNextSearch()
            onceAt("-wake") { trigger(kind) }
            miss()
            leaveInTheNextSearch()
            assertTrue("tried at once", openingTries())
            assertWaits(15_000)
            assertWaits(60_000)
        }

    /** Also when it is saved as the attempt gives back, before its miss is counted, and just after that. */
    @Test
    fun anAttemptDuringWhichAWalkIsSavedIsTheFirstMiss() =
        both.forEach(listOf("the search", "the releases", "the end line")) { moment ->
            repeat(3) { miss() }
            when (moment) {
                "the search" ->
                    onceAt("next") {
                        rig.handOff.walkSaved()
                        rig.handOff.left()
                    }
                "the releases" -> onceAt("-wake") { rig.handOff.walkSaved() }
                else ->
                    rig.onLog = {
                        rig.onLog = {}
                        rig.handOff.walkSaved()
                    }
            }
            miss()
            assertWaits(15_000)
        }

    /** It ends the search, whose miss comes before that of its own attempt. */
    @Test
    fun aPairingDuringASearchIsFollowedByTheFirstMiss() {
        repeat(3) { miss() }
        onceAt("next") {
            rig.handOff.paired()
            leaveInTheNextSearch()
        }
        clock.move(5 * MINUTE)
        rig.handOff.appOpened()
        rig.awaitIdle()
        assertWaits(15_000)
        assertWaits(60_000)
    }

    @Test
    fun aSavedWalkDoesNotShortenTheWaitAfterNoWifi() =
        both.forEach(listOf("before", "during")) { saved ->
            rig.hasWifi = false
            if (saved == "before") {
                rig.handOff.walkSaved()
                rig.awaitIdle()
            } else {
                onceAt("-wake") { rig.handOff.walkSaved() }
                miss()
            }
            assertWaits(5 * MINUTE)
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

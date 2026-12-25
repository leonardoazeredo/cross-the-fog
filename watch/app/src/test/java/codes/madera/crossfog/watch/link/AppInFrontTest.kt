package codes.madera.crossfog.watch.link

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test

/** What the activity and the recorder say, and a real hand-off after it. */
class AppInFrontTest {
    @get:Rule internal val both = HandOffRule()

    private val rig get() = both.rig
    private val front by lazy { AppInFront(rig.handOff::appOpened, rig.handOff::left) }
    private val activity = Any()

    /** A process that has just begun. */
    @Before
    fun before() {
        both.renew(inFront = false)
        rig.at["recording?"] = { rig.isRecording = front.mayBeRecording() }
    }

    @After
    fun after() = rig.awaitIdle()

    /** Without a phone each attempt is over at once. */
    private fun assertAttempts(
        expected: Int,
        what: String = "attempts",
    ) {
        rig.awaitIdle()
        assertEquals(what, expected, rig.count("+net"))
    }

    @Test
    fun theFirstOpeningOfAProcessTriesOnceTheDraftWasRead() {
        front.resumed(activity)
        assertAttempts(0, "before it was read")
        assertTrue(front.mayBeRecording())
        front.draftRead { false }
        assertAttempts(1)
        assertFalse(front.mayBeRecording())
    }

    @Test
    fun anOpeningInTheMiddleOfAWalkAfterARestartDoesNotTry() {
        front.resumed(activity)
        front.draftRead { true }
        front.lookedAtAgain(activity)
        assertAttempts(0)
        assertTrue(front.mayBeRecording())
    }

    @Test
    fun theRecorderIsAskedAtEachOpening() {
        var active = false
        front.draftRead { active }
        front.resumed(activity)
        assertAttempts(1)
        (rig.clock as ManualClock).move(HOUR)
        active = true
        front.lookedAtAgain(activity)
        assertAttempts(1, "while it records")
        active = false
        front.lookedAtAgain(activity)
        assertAttempts(2, "after it")
    }

    /** The recorder can be there before the activity, or after it has gone. */
    @Test
    fun aDraftThatIsReadWithNoActivityLeavesTheTryToTheNextOpening() {
        front.draftRead { false }
        assertAttempts(0)
        front.resumed(activity)
        assertAttempts(1)
    }

    @Test
    fun aDraftThatIsReadAfterTheAppWasLeftDoesNotTry() {
        front.resumed(activity)
        front.stopped(activity, changingConfigurations = false)
        front.draftRead { false }
        assertAttempts(0)
    }

    @Test
    fun aLookAtTheWatchAndAResumeRightAfterItGiveOneTry() {
        front.draftRead { false }
        front.resumed(activity)
        assertAttempts(1)
        (rig.clock as ManualClock).move(HOUR)
        front.lookedAtAgain(activity)
        front.resumed(activity)
        assertAttempts(2)
    }

    @Test
    fun aLookAtTheWatchAfterTheActivityStoppedIsNoOpening() {
        front.draftRead { false }
        front.resumed(activity)
        assertAttempts(1)
        front.stopped(activity, changingConfigurations = false)
        (rig.clock as ManualClock).move(HOUR)
        front.lookedAtAgain(activity)
        rig.handOff.walkSaved()
        assertAttempts(1, "with the app away")
    }

    /** The end of a try that searches, as the activity stops. */
    private fun lineAfter(stop: () -> Unit): String {
        front.draftRead { false }
        val gate = rig.holdAt("next")
        front.resumed(activity)
        gate.awaitArrival("the search")
        stop()
        gate.open()
        rig.awaitIdle()
        return rig.loggedByHandOff.single()
    }

    @Test
    fun aStoppedActivityEndsATry() = assertEquals("hand-off: left", lineAfter { front.stopped(activity, changingConfigurations = false) })

    @Test
    fun anActivityThatIsMadeAgainEndsNone() =
        assertEquals("hand-off: nothing found", lineAfter { front.stopped(activity, changingConfigurations = true) })

    @Test
    fun anActivityWhosePlaceAnotherHasTakenEndsNoneUntilThatStopsToo() {
        val next = Any()
        val line =
            lineAfter {
                front.resumed(next)
                front.stopped(activity, changingConfigurations = false)
            }
        assertEquals("hand-off: nothing found", line)
        front.stopped(next, changingConfigurations = false)
        rig.handOff.walkSaved()
        assertAttempts(1, "with the app away")
    }

    /** The one made again is all there is, so its stop is that of the app. */
    @Test
    fun anActivityThatWasMadeAgainIsForgotten() {
        front.draftRead { false }
        front.resumed(activity)
        front.stopped(activity, changingConfigurations = true)
        val again = Any()
        front.resumed(again)
        assertAttempts(1)
        front.stopped(again, changingConfigurations = false)
        rig.handOff.walkSaved()
        assertAttempts(1, "with the app away")
    }

    private companion object {
        const val HOUR = 3_600_000L
    }
}

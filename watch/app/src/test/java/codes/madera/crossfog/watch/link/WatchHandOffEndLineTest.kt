package codes.madera.crossfog.watch.link

import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import java.net.InetSocketAddress

/**
 * What the log says of an attempt: one line for each of a paired watch, the first that fits, and none for another.
 * [HandOffRig.close] checks after every test that the line comes last, and that there are as many as attempts.
 */
class WatchHandOffEndLineTest {
    @get:Rule internal val both = HandOffRule()

    private val rig get() = both.rig
    private val phone get() = both.phone

    private class Case(
        private val name: String,
        val line: String,
        val arrange: () -> Unit,
    ) {
        override fun toString() = name
    }

    /** On the attempt's own thread, so that it is there before the next step. */
    private fun at(
        step: String,
        call: () -> Unit,
    ) {
        rig.at[step] = {
            rig.at.remove(step)
            call()
        }
    }

    private fun lose() = rig.requests.last().onLost()

    private val throwing = { throw IllegalStateException() }

    private val cases =
        listOf(
            Case("the phone hangs up", "closed PEER_CLOSED") { atTheWalk { phone.hangUp() } },
            Case("a stop in a ready session", "closed LOCAL") { atTheWalk { rig.handOff.stop() } },
            Case("another phone in a ready session", "closed LOCAL") { atTheWalk { rig.handOff.forgetPhone() } },
            Case("a network lost in a ready session", "closed LOCAL") { atTheWalk { lose() } },
            Case("a stop", "stopped") { at("next") { rig.handOff.stop() } },
            Case("another phone", "stopped") { at("next") { rig.handOff.forgetPhone() } },
            Case("leaving", "left") { at("next") { rig.handOff.left() } },
            Case("a lost network", "network lost") { at("next") { lose() } },
            Case("no Wi-Fi", "no Wi-Fi") { rig.hasWifi = false },
            Case("nobody found", "nothing found") {},
            Case("an address that refuses", "nothing found") {
                rig.address = refusing
                rig.refusing += refusing
            },
            Case("no key", "IllegalStateException") { at("load", throwing) },
            Case("a request for Wi-Fi that throws", "IllegalStateException") { at("+net", throwing) },
            Case("a search that throws", "IllegalStateException") { at("next", throwing) },
            // More than one fits.
            Case("a stop after the network was lost", "stopped") { atNext({ lose() }, { rig.handOff.stop() }) },
            Case("a network lost after a stop", "stopped") { atNext({ rig.handOff.stop() }, { lose() }) },
            Case("leaving after the network was lost", "left") { atNext({ lose() }, { rig.handOff.left() }) },
            Case("a network lost after leaving", "left") { atNext({ rig.handOff.left() }, { lose() }) },
            Case("a stop after leaving", "stopped") { atNext({ rig.handOff.left() }, { rig.handOff.stop() }) },
            Case("leaving after a stop", "stopped") { atNext({ rig.handOff.stop() }, { rig.handOff.left() }) },
            Case("a throw after a stop", "stopped") { atNext({ rig.handOff.stop() }, throwing) },
            Case("a stop after no Wi-Fi", "stopped") {
                rig.hasWifi = false
                at("-net") { rig.handOff.stop() }
            },
            Case("leaving after nobody was found", "left") { at("-net") { rig.handOff.left() } },
        )

    /** While the walk is on its way, so in a session that is ready at both ends. */
    private fun atTheWalk(call: () -> Unit) {
        rig.address = phone.address
        rig.walk(ID_A)
        phone.onStore = {
            phone.onStore = {}
            call()
        }
    }

    private fun atNext(
        first: () -> Unit,
        second: () -> Unit,
    ) = at("next") {
        first()
        second()
    }

    /** An address nobody listens on. */
    private val refusing = InetSocketAddress(LOOPBACK, 9)

    @Test
    fun eachWayAnAttemptCanEndGivesOneLine() =
        both.forEach(cases) { case ->
            case.arrange()
            rig.handOff.walkSaved()
            rig.awaitIdle()
            // The connection refused on the way has one of its own.
            val lines = rig.loggedByHandOff - "hand-off: ConnectException"
            assertEquals(listOf("hand-off: ${case.line}"), lines)
        }

    /** The first is stopped by it, and the second finds nobody. */
    @Test
    fun aPairingGivesTheAttemptItEndsTheLineOfAStop() {
        at("next") { rig.handOff.paired() }
        rig.handOff.walkSaved()
        rig.awaitIdle()
        assertEquals(listOf("hand-off: stopped", "hand-off: nothing found"), rig.loggedByHandOff)
    }

    /** The driver then has a line for what was thrown, and the session none for how it ended. */
    @Test
    fun aReadySessionThatBreaksAtItsEndHasALineToo() {
        rig.address = phone.address
        at("closing") { throw IllegalStateException() }
        rig.handOff.walkSaved()
        rig.awaitStep("ready")
        phone.hangUp()
        rig.awaitIdle()
        assertEquals(listOf("hand-off: closed CALL_FAILED"), rig.loggedByHandOff)
    }

    @Test
    fun aWatchThatIsNotPairedSaysNothingHoweverItEnds() {
        rig.link.pins.clear()
        val ends =
            listOf<() -> Unit>(
                {},
                { rig.handOff.stop() },
                { rig.handOff.left() },
                { rig.handOff.forgetPhone() },
            )
        for (end in ends) {
            rig.handOff.appOpened()
            rig.awaitIdle()
            at("link", end)
            rig.handOff.walkSaved()
            rig.awaitIdle()
        }
        assertEquals(emptyList<String>(), rig.logged.toList())
    }

    /** It is not known then whether the watch is paired, but a failure is news. */
    @Test
    fun aLinkThatCannotBeBuiltIsNamedByItsClass() =
        both.forEach(listOf("alone", "after a stop")) { case ->
            at("link") {
                if (case == "after a stop") rig.handOff.stop()
                error("no link")
            }
            rig.handOff.walkSaved()
            rig.awaitIdle()
            assertEquals(listOf("hand-off: IllegalStateException"), rig.logged.toList())
        }

    @Test
    fun aLogThatThrowsChangesNothing() {
        rig.hasWifi = false
        rig.onLog = { throw IllegalStateException() }
        rig.handOff.walkSaved()
        rig.awaitIdle()
        rig.assertServes(phone, ID_A)
        assertEquals(1, rig.logged.count { it == "hand-off: no Wi-Fi" })
    }
}

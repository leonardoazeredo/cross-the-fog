package codes.madera.crossfog.watch.link

import codes.madera.crossfog.link.CloseReason
import codes.madera.crossfog.link.LinkConfig
import codes.madera.crossfog.link.spkiHash
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException

/** What each end of a connection, of the window and of the network makes of the state. */
class WatchPairingTest {
    @get:Rule val tmp: TemporaryFolder = TemporaryFolder()

    private lateinit var rig: PairingRig
    private val opened = mutableListOf<AutoCloseable>()

    private fun newRig() = PairingRig(tmp.newFolder())

    @Before
    fun before() {
        rig = newRig()
    }

    @After
    fun after() {
        opened.forEach { it.close() }
        rig.close()
    }

    /** A rig of its own for each of [cases], as each leaves another state. */
    private fun <T> forEach(
        cases: Iterable<T>,
        test: (T) -> Unit,
    ) = cases.forEach {
        rig.close()
        rig = newRig()
        try {
            test(it)
        } catch (e: Throwable) {
            throw AssertionError("$it: ${e.message}", e)
        }
    }

    private val server get() = rig.servers.last()

    private fun stranger(code: PairingCode) =
        LoopbackSocket().also {
            opened += it
            it.connect(code.scanned().address(), 0)
        }

    private fun awaitConnectionOver(times: Int = 1) =
        eventually("the end of connection $times") {
            val accepted = server.accepted.toList()
            accepted.size >= times && accepted.take(times).all { it.isClosed }
        }

    private fun awaitEnd(state: PairingState) {
        rig.awaitState(state)
        rig.awaitIdle()
        assertEquals("the state after the end", state, rig.state)
    }

    // The code.

    @Test
    fun aPhoneThatScansTheCodePairs() {
        val code = rig.openToCode()
        val (phone, gate) = rig.phoneHeldAt(1, code.scanned())
        rig.awaitState(PairingState.Pairing)
        gate.open()
        phone.assertPairs()
        awaitEnd(PairingState.Paired)
        rig.assertStored(HandOffKeys.phone)
        val names = listOf("Idle", "Starting", "Showing", "Pairing", "Paired")
        assertEquals(names, rig.states.map { it.toString().substringBefore('(') })
        assertEquals("pairing ended: Paired", rig.logged.single())
    }

    @Test
    fun aStateNamesItsNoticeAndNotItsCode() {
        val shown = PairingState.Showing(PairingCode("crossfog:1:made-up"), PairingNotice.WRONG_CODE)
        assertEquals("Showing(code=PairingCode, notice=WRONG_CODE)", shown.toString())
    }

    // Wrong codes.

    @Test
    fun afterAWrongCodeTheSameOneStillPairs() {
        val code = rig.openToCode()
        rig.phone(code.scanned().withCode()).assertIsRefused()
        assertSame(code, rig.awaitCode(PairingNotice.WRONG_CODE))
        rig.assertStored(null)
        rig.phone(code.scanned()).assertPairs()
        awaitEnd(PairingState.Paired)
    }

    /** The code's tries and its end are the session's until then. */
    @Test
    fun theNextConnectionWaitsForTheEndOfTheDriver() {
        val code = rig.openToCode()
        val gate = rig.holdAt("closed")
        val refused = rig.phone(code.scanned().withCode())
        gate.awaitArrival("the end of the session")
        val next = rig.phone(code.scanned())
        // Longer than the attempt waits between two looks.
        Thread.sleep(100)
        assertEquals(1, server.accepted.size)
        assertEquals(PairingState.Pairing, rig.state)
        gate.open()
        refused.assertIsRefused()
        next.assertPairs()
    }

    @Test
    fun theThirdWrongCodeEndsTheAttemptWhoeverSentThem() {
        val code = rig.openToCode()
        val hosts = listOf(HandOffKeys.other, HandOffKeys.phone, HandOffKeys.other)
        hosts.forEachIndexed { n, host ->
            rig.phone(code.scanned().withCode(), host).assertIsRefused()
            if (n < 2) awaitConnectionOver(n + 1)
        }
        awaitEnd(PairingState.TooManyTries)
        assertEquals(1, rig.states.count { it is PairingState.Ended })
        rig.assertPairsAgain()
    }

    // The window.

    @Test
    fun withNobodyThereTheCodeExpires() {
        rig.openToCode()
        rig.moveClock(5 * 60_000 - 1)
        val looks = server.looks.get()
        eventually("two more looks at the clock") { server.looks.get() >= looks + 2 }
        assertTrue("a moment too soon", rig.state is PairingState.Showing)
        rig.moveClock(1)
        awaitEnd(PairingState.Expired)
        rig.assertPairsAgain()
    }

    @Test
    fun aCodeAcceptedInTimeStillPairsAfterTheWindow() {
        val (phone, gate) = rig.phoneHeldAt(3, rig.openToCode().scanned())
        rig.moveClock(5 * 60_000)
        gate.open()
        phone.assertPairs()
        awaitEnd(PairingState.Paired)
    }

    @Test
    fun aCodeThatComesAfterTheWindowIsRefusedAsExpired() {
        val (phone, gate) = rig.phoneHeldAt(1, rig.openToCode().scanned())
        rig.moveClock(5 * 60_000)
        gate.open()
        phone.assertIsRefused()
        awaitEnd(PairingState.Expired)
        assertEquals(1, rig.states.count { it is PairingState.Showing })
        rig.assertStored(null)
    }

    @Test
    fun aConnectionThatIsCutAfterTheWindowLeavesAnExpiredCode() =
        // Before the proof, and with the code accepted: the window is the news in both.
        forEach(listOf(1, 3)) { write ->
            val (phone, _) = rig.phoneHeldAt(write, rig.openToCode().scanned())
            rig.moveClock(5 * 60_000)
            phone.cut()
            awaitEnd(PairingState.Expired)
        }

    @Test
    fun aStrangerThatIsCutAfterTheWindowLeavesAnExpiredCode() {
        val stranger = stranger(rig.openToCode())
        rig.awaitStep("start")
        rig.moveClock(5 * 60_000)
        stranger.close()
        awaitEnd(PairingState.Expired)
    }

    /** Else the offer refuses a code that this still counts as in time, which reads as one try too many. */
    @Test
    fun theAttemptsWindowIsOverNoLaterThanTheOffers() {
        val clock = rig.clock as ManualClock
        rig.at["listen"] = {
            var looks = 0
            clock.onRead = { if (++looks == 2) clock.move(1_000) }
        }
        val code = rig.openToCode()
        clock.onRead = {}
        val (_, gate) = rig.phoneHeldAt(1, code.scanned().withCode())
        rig.moveClock(5 * 60_000 - 1_000)
        gate.open()
        awaitEnd(PairingState.Expired)
        assertEquals("tries", listOf(CloseReason.PAIRING_REFUSED), rig.reasons.toList())
    }

    // Connections that are lost.

    @Test
    fun aConnectionLostBeforeTheProofShowsTheSameCodeAgain() {
        val code = rig.openToCode()
        val (phone, _) = rig.phoneHeldAt(1, code.scanned())
        rig.awaitState(PairingState.Pairing)
        phone.cut()
        assertSame(code, rig.awaitCode(PairingNotice.CONNECTION_LOST))
        rig.phone(code.scanned()).assertPairs()
        awaitEnd(PairingState.Paired)
        assertEquals(listOf("pairing ready, then: ${rig.reasons.first()}", "pairing ended: Paired"), rig.pairingLines)
    }

    /** The code is spent by then, so it cannot be shown again. */
    @Test
    fun aConnectionLostWithTheCodeAcceptedFails() {
        val (phone, _) = rig.phoneHeldAt(3, rig.openToCode().scanned())
        phone.cut()
        awaitEnd(PairingState.Failed)
        rig.assertStored(null)
        rig.assertPairsAgain()
    }

    @Test
    fun aConnectionThatWasNeverReadyChangesNothingOnTheScreen() {
        val code = rig.openToCode()
        stranger(code).close()
        awaitConnectionOver(1)
        rig.phone(code.scanned().withCode()).assertIsRefused()
        rig.awaitCode(PairingNotice.WRONG_CODE)
        val before = rig.states.size
        stranger(code).close()
        awaitConnectionOver(3)
        val looks = server.looks.get()
        eventually("another wait") { server.looks.get() > looks }
        assertEquals("the notice stays too", before, rig.states.size)
        assertEquals(1, rig.states.count { it == PairingState.Pairing })
    }

    /** Its driver ends without a word, and the code is as good as before. */
    @Test
    fun aSessionThatCannotBeMadeChangesNothingEither() {
        val code = rig.openToCode()
        rig.at["session"] = {
            rig.at.remove("session")
            error("no engine")
        }
        stranger(code)
        awaitConnectionOver()
        assertEquals("link session: IllegalStateException", rig.logged.single())
        rig.phone(code.scanned()).assertPairs()
        assertEquals(1, rig.states.count { it is PairingState.Showing })
    }

    /** Its clock is moved by [PairingRig.runOut] alone, and the code lasts so long that no move makes it too old. */
    private fun strangersRunOut(config: LinkConfig) {
        rig.close()
        rig = PairingRig(tmp.newFolder(), config = config.copy(pairingWindowMs = ENDLESS.confirmTimeoutMs))
    }

    /** No limit of the driver's could have ended the wait for the stranger's end of the stream. */
    @Test
    fun aHostWhoseHandshakeRanOutIsCutAtOnceAndThePhoneBehindItPairs() {
        strangersRunOut(ENDLESS.copy(handshakeTimeoutMs = RUNS_OUT_MS))
        val code = rig.openToCode()
        stranger(code)
        rig.awaitStep("start")
        val phone = rig.phone(code.scanned())
        rig.runOut()
        phone.assertPairs()
        awaitEnd(PairingState.Paired)
        assertEquals(listOf(CloseReason.TIMEOUT, CloseReason.PAIRING_COMPLETE), rig.reasons.toList())
        assertEquals(listOf("pairing never ready: TIMEOUT", "pairing ended: Paired"), rig.pairingLines)
    }

    /** The first run on a real watch needs this: the limits are guesses. */
    @Test
    fun aPhoneWhoseProofIsOverdueIsLoggedByWhatEndedIt() {
        strangersRunOut(ENDLESS.copy(confirmTimeoutMs = RUNS_OUT_MS))
        val (phone, _) = rig.phoneHeldAt(1, rig.openToCode().scanned())
        rig.runOut()
        phone.cut()
        rig.awaitCode(PairingNotice.CONNECTION_LOST)
        assertEquals(listOf("pairing ready, then: TIMEOUT"), rig.pairingLines)
    }

    @Test
    fun aHostWhoseSocketThrowsAsItIsCutIsCutAllTheSame() {
        strangersRunOut(ENDLESS.copy(handshakeTimeoutMs = RUNS_OUT_MS))
        val code = rig.openToCode()
        stranger(code)
        rig.awaitStep("start")
        rig.at["socket closed"] = { busy() }
        rig.runOut()
        awaitConnectionOver()
        eventually("the line") { "pairing: IOException" in rig.logged }
        rig.at.remove("socket closed")
        rig.phone(code.scanned()).assertPairs()
        awaitEnd(PairingState.Paired)
    }

    @Test
    fun hostsThatStaySilentAreCutOneAfterTheOtherAndThePhoneBehindThemPairs() {
        strangersRunOut(ENDLESS.copy(handshakeTimeoutMs = RUNS_OUT_MS))
        val code = rig.openToCode()
        repeat(2) { stranger(code) }
        val phone = rig.phone(code.scanned())
        rig.runOut(1)
        rig.runOut(2)
        phone.assertPairs()
        awaitEnd(PairingState.Paired)
        val ends = listOf(CloseReason.TIMEOUT, CloseReason.TIMEOUT, CloseReason.PAIRING_COMPLETE)
        assertEquals(ends, rig.reasons.toList())
        assertEquals("a silent host was shown", 1, rig.states.count { it is PairingState.Showing })
    }

    @Test
    fun aHostThatSpeaksTlsAndThenNothingIsCutWhenItsHelloIsOverdue() {
        strangersRunOut(ENDLESS.copy(helloTimeoutMs = RUNS_OUT_MS))
        val code = rig.openToCode()
        val host = TlsOnlyHost(code.scanned().address()).also(opened::add)
        host.awaitSecure()
        rig.runOut()
        host.awaitCut()
        rig.phone(code.scanned()).assertPairs()
        awaitEnd(PairingState.Paired)
        assertEquals(listOf(CloseReason.TIMEOUT, CloseReason.PAIRING_COMPLETE), rig.reasons.toList())
        assertEquals("the stranger was never shown", 1, rig.states.count { it is PairingState.Showing })
    }

    @Test
    fun aHandshakeThatFailsIsLoggedInOneWord() {
        val code = rig.openToCode()
        stranger(code).getOutputStream().write("not a handshake".toByteArray())
        awaitConnectionOver()
        eventually("the line") { rig.pairingLines == listOf("pairing never ready: TLS_FAILED") }
        rig.phone(code.scanned()).assertPairs()
    }

    // The store.

    @Test
    fun aStoreThatThrowsFailsAndTheOldPinStays() =
        forEach(listOf<() -> Throwable>({ IOException() }, { OutOfMemoryError() })) { fault ->
            rig.stored.put(HandOffKeys.other.spkiHash())
            rig.at["store"] = { throw fault() }
            val phone = rig.phone(rig.openToCode().scanned())
            awaitEnd(PairingState.Failed)
            phone.awaitEnd()
            assertTrue("the phone holds the watch's key", phone.pins.get() == null)
            rig.assertStored(HandOffKeys.other)
            // The driver says it of what the session does not catch.
            val said = if (fault() is Exception) "pairing: IOException" else "link session: OutOfMemoryError"
            assertEquals(1, rig.logged.count { it == said })
        }

    /** The store is the news then, not the window. */
    @Test
    fun aStoreThatThrowsAfterTheWindowFailsToo() {
        rig.at["store"] = {
            rig.moveClock(5 * 60_000)
            busy()
        }
        rig.phone(rig.openToCode().scanned())
        awaitEnd(PairingState.Failed)
    }

    /** A look at the old pin that fails is a store that failed: nothing was written. */
    @Test
    fun aStoreThatCannotSayWhatItHeldWritesNothing() {
        val code = rig.openToCode()
        rig.at["get"] = { busy() }
        rig.phone(code.scanned()).awaitEnd()
        awaitEnd(PairingState.Failed)
        assertEquals(0, rig.count("store"))
        val lines = listOf("pairing: IOException", "pairing ready, then: STORE_FAILED", "pairing ended: Failed")
        assertEquals(lines, rig.pairingLines)
    }

    @Test
    fun aConnectionCutAfterTheStoreAndBeforeTheLastMessageIsPaired() {
        val gate = rig.holdAt("stored")
        val phone = rig.phone(rig.openToCode().scanned())
        gate.awaitArrival("the store")
        phone.cut()
        gate.open()
        awaitEnd(PairingState.Paired)
        assertFalse(phone.awaitEnd() == CloseReason.PAIRING_COMPLETE)
        rig.assertStored(HandOffKeys.phone)
    }

    /** The reasons a session can give after the store, and none at all. */
    @Test
    fun whateverEndsTheSessionAfterTheStoreItIsPaired() =
        forEach(listOf("write", "before closed")) { where ->
            rig.at["stored"] = { rig.at[where] = { throw IOException() } }
            rig.phone(rig.openToCode().scanned())
            awaitEnd(PairingState.Paired)
            assertEquals(if (where == "write") listOf(CloseReason.WRITE_FAILED) else emptyList(), rig.reasons.toList())
            rig.assertStored(HandOffKeys.phone)
        }

    /** A driver's end with no reason, once the connection was ready. */
    @Test
    fun aReadyConnectionThatEndsWithoutAWordFails() {
        rig.at["before closed"] = { error("no word") }
        val (phone, _) = rig.phoneHeldAt(1, rig.openToCode().scanned())
        rig.awaitState(PairingState.Pairing)
        phone.cut()
        awaitEnd(PairingState.Failed)
        assertEquals(0, rig.reasons.size)
    }

    /** Until the driver's end the phone may not have its last message. */
    @Test
    fun aPairingIsShownWhileTheDriverStillRunsAndWifiIsHeldUntilItsEnd() {
        val gate = rig.gate()
        // The session's thread, without which the driver cannot end. The last message goes out meanwhile.
        rig.at["closed"] = { gate.hold() }
        rig.phone(rig.openToCode().scanned())
        rig.awaitState(PairingState.Paired)
        eventually("the server's end") { server.isClosed }
        assertFalse("the connection was cut", server.accepted.single().isClosed)
        assertEquals(0, rig.count("release"))
        gate.open()
        rig.awaitIdle()
        assertEquals(1, rig.count("release"))
    }

    // Another phone.

    @Test
    fun onlyAnotherPhonesPinIsReported() =
        forEach(listOf(HandOffKeys.other to 1, HandOffKeys.phone to 0, null to 1)) { (before, times) ->
            before?.let { rig.stored.put(it.spkiHash()) }
            rig.phone(rig.openToCode().scanned()).assertPairs()
            awaitEnd(PairingState.Paired)
            assertEquals(times, rig.count("replaced"))
            if (times == 1) assertTrue("before the write", rig.steps.indexOf("stored") < rig.steps.indexOf("replaced"))
        }

    @Test
    fun aReportThatThrowsStillPairs() =
        forEach(listOf<() -> Throwable>({ IllegalStateException() }, { OutOfMemoryError() })) { fault ->
            rig.at["replaced"] = { throw fault() }
            rig.phone(rig.openToCode().scanned()).assertPairs()
            awaitEnd(PairingState.Paired)
            assertEquals(1, rig.logged.count { it == "pairing: ${fault().javaClass.simpleName}" })
        }

    /** It can have replaced the pin before it threw. */
    @Test
    fun aWriteThatThrowsIsReportedToo() {
        rig.stored.put(HandOffKeys.other.spkiHash())
        rig.at["stored"] = { throw IOException() }
        rig.phone(rig.openToCode().scanned())
        awaitEnd(PairingState.Failed)
        assertEquals(1, rig.count("replaced"))
    }

    // The network.

    @Test
    fun withNoNetworkItSaysSo() {
        rig.hasWifi = false
        rig.pairing.open()
        awaitEnd(PairingState.NoWifi)
        assertEquals(0, rig.servers.size)
        assertEquals("pairing ended: NoWifi", rig.logged.single())
        rig.assertPairsAgain()
    }

    @Test
    fun anAddressThatIsLostWithNoConnectionOpenEndsTheAttempt() {
        rig.openToCode()
        rig.requests.single().onLost()
        awaitEnd(PairingState.NoWifi)
        rig.assertPairsAgain()
    }

    /** The open connection comes to its own end first; only then is the code gone. */
    @Test
    fun anAddressThatIsLostDuringAConnectionDoesNotCutIt() {
        val (phone, gate) = rig.phoneHeldAt(1, rig.openToCode().scanned())
        rig.requests.single().onLost()
        gate.open()
        phone.assertPairs()
        awaitEnd(PairingState.Paired)
    }

    @Test
    fun aCodeForAnAddressThatIsLostIsNotShownAgain() =
        forEach(listOf("wrong", "cut", "stranger")) { how ->
            val code = rig.openToCode()
            val gate = rig.holdAt(if (how == "stranger") "session" else "before closed")
            when (how) {
                "wrong" -> rig.phone(code.scanned().withCode())
                "cut" -> rig.phoneHeldAt(1, code.scanned()).first.cut()
                else -> stranger(code).close()
            }
            gate.awaitArrival("the connection")
            rig.requests.single().onLost()
            gate.open()
            awaitEnd(PairingState.NoWifi)
            assertEquals(1, rig.states.count { it is PairingState.Showing })
        }

    /** The socket on it goes along, and is heard before Android's callback. */
    @Test
    fun aSocketThatFailsBeforeItsAddressIsToldAsLostIsThatNetworksEnd() =
        listOf("listen", "accept").forEach { step ->
            rig.close()
            // Longer than this test waits for anything: only the callback ends the look for it.
            rig = PairingRig(tmp.newFolder(), acceptMs = 60_000)
            rig.at[step] = { throw IOException() }
            rig.pairing.open()
            eventually("the failure of the socket") { "pairing: IOException" in rig.logged }
            assertEquals("$step: the end is shown too soon", 0, rig.states.count { it is PairingState.Ended })
            rig.requests.single().onLost()
            awaitEnd(PairingState.NoWifi)
        }

    @Test
    fun aSocketThatFailsOnAnAddressThatStaysFails() {
        rig.at["accept"] = { throw IOException() }
        rig.pairing.open()
        awaitEnd(PairingState.Failed)
    }

    // The ways out.

    @Test
    fun aThrowFromAnyPartFailsAndEverythingElseIsGivenBack() {
        val faults = listOf<() -> Throwable>({ IllegalStateException() }, { OutOfMemoryError() })
        val parts = listOf("pins", "wifi", "await", "listen", "accept", "start")
        forEach(parts.flatMap { part -> faults.map { part to it } }) { (part, fault) ->
            rig.at[part] = { throw fault() }
            rig.pairing.open()
            if (part == "start") rig.phone(rig.awaitCode().scanned()).awaitEnd()
            awaitEnd(PairingState.Failed)
            assertEquals("pairing: ${fault().javaClass.simpleName}", rig.logged.first())
            rig.assertPairsAgain()
        }
    }

    @Test
    fun aServerSocketWhoseCloseThrowsDoesNotKeepWifi() {
        rig.openToCode()
        rig.at["server closed"] = { busy() }
        rig.requests.single().onLost()
        awaitEnd(PairingState.NoWifi)
        assertEquals(1, rig.count("release"))
    }

    /** The server is closed before the connection is over, when the phone's key is stored already. */
    @Test
    fun aServerSocketWhoseCloseThrowsOnceThePhoneIsStoredIsPaired() {
        rig.at["server closed"] = { busy() }
        rig.phone(rig.openToCode().scanned()).assertPairs()
        awaitEnd(PairingState.Paired)
        rig.assertStored(HandOffKeys.phone)
    }

    @Test
    fun aLogThatThrowsTooDoesNotKeepWifi() {
        rig.openToCode()
        rig.at["server closed"] = { busy() }
        rig.at["log"] = { error("full") }
        rig.requests.single().onLost()
        awaitEnd(PairingState.NoWifi)
        assertEquals(1, rig.count("release"))
    }

    @Test
    fun aSocketWhoseCloseThrowsDoesNotHideWhyItsDriverDidNotStart() {
        rig.at["start"] = { error("no thread") }
        rig.at["socket closed"] = { busy() }
        stranger(rig.openToCode())
        awaitEnd(PairingState.Failed)
        val lines = listOf("pairing: IOException", "pairing: IllegalStateException", "pairing ended: Failed")
        assertEquals(lines, rig.pairingLines)
    }

    /** The next one was asked for before the release, so it waits for this very thread. */
    @Test
    fun aReleaseThatThrowsIsLoggedAndTheNextAttemptRuns() {
        rig.at["release"] = {
            rig.at.remove("release")
            rig.pairing.again()
            error("not registered")
        }
        rig.phone(rig.openToCode().scanned()).assertPairs()
        eventually("the second attempt's code") { rig.states.count { it is PairingState.Showing } == 2 }
        assertEquals(listOf("pairing: IllegalStateException", "pairing ended: Paired"), rig.logged.toList())
        assertEquals(1, rig.count("thread"))
    }

    @Test
    fun aThreadThatCannotStartFailsAndTheNextTryPairs() {
        rig.at["thread"] = { throw OutOfMemoryError() }
        rig.pairing.open()
        assertEquals(PairingState.Failed, rig.state)
        assertEquals("pairing: OutOfMemoryError", rig.logged.single())
        rig.at.clear()
        rig.pairing.again()
        rig.phone(rig.awaitCode().scanned()).assertPairs()
    }

    // Another code.

    @Test
    fun anotherAttemptHasAnotherCodeAndRefusesTheOldOne() {
        val old = rig.openToCode()
        rig.moveClock(5 * 60_000)
        awaitEnd(PairingState.Expired)
        rig.pairing.again()
        val new = rig.awaitCode()
        assertNotSame(old, new)
        assertFalse("the old code is shown again", old.scanned().code().contentEquals(new.scanned().code()))
        assertTrue("the code names an old port", new.scanned().address().port == server.localPort)
        assertTrue("the old socket is open", rig.servers.first().isClosed)
        rig.phone(new.scanned().withCode(old.scanned().code())).assertIsRefused()
        assertSame(new, rig.awaitCode(PairingNotice.WRONG_CODE))
        rig.phone(new.scanned()).assertPairs()
    }
}

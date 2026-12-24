package codes.madera.crossfog.watch.link

import codes.madera.crossfog.link.CloseReason
import codes.madera.crossfog.link.LinkConfig
import codes.madera.crossfog.link.RouteOffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Whole hand-offs with a real phone end on 127.0.0.1, on the real clock: the session ends by its own silence limit. */
class WatchHandOffSessionTest {
    @get:Rule val tmp: TemporaryFolder = TemporaryFolder()

    private val phone = TestPhone()
    private val rig by lazy { HandOffRig(tmp.newFolder(), RealClock, LinkConfig(silenceTimeoutMs = 300)) }
    private val opened = mutableListOf<AutoCloseable>(phone)

    @After
    fun after() {
        try {
            rig.close()
        } finally {
            opened.forEach { it.close() }
        }
    }

    /** What answers there does not hold the phone's key. */
    private fun wrongHost() = TestPhone(HandOffKeys.other).also(opened::add)

    private fun handOff() {
        rig.handOff.walkSaved()
        rig.awaitIdle()
    }

    private fun assertWentOut() {
        assertEquals(listOf(ID_A), phone.stored.toList())
        assertEquals(0, rig.link.outbox.queuedCount())
        assertEquals("the watch ended the session", CloseReason.LOCAL, rig.reasons.last().reason)
        assertEquals("one session", 1, phone.sessions.get())
    }

    @Test
    fun aWalkGoesOutOverTheLastAddress() {
        rig.address = phone.address
        rig.walk(ID_A)
        handOff()
        assertWentOut()
        assertEquals("no discovery", 0, rig.count("+multi"))
        assertEquals("the address is stored already", 0, rig.stored.size)
        assertEquals(listOf("-net", "-wake"), rig.steps.takeLast(2))
    }

    @Test
    fun withAWrongLastAddressItGoesOutOverTheOneDiscoveredWhichIsStored() {
        val old = TestHost().also(opened::add)
        rig.address = old.address
        rig.refusing += old.address
        rig.found += phone.address
        rig.walk(ID_A)
        handOff()
        assertWentOut()
        assertEquals(listOf(phone.address), rig.stored.toList())
        assertEquals(listOf(old.address, phone.address), rig.dialled.toList())
    }

    @Test
    fun aLastAddressThatRefusedIsDialledAgainWhenDiscoveryFindsIt() {
        rig.address = phone.address
        rig.refusing += phone.address
        rig.found += phone.address
        rig.at["+disc"] = { rig.refusing.clear() }
        rig.walk(ID_A)
        handOff()
        assertWentOut()
        assertEquals("not stored again", 0, rig.stored.size)
    }

    @Test
    fun aRefusedWalkIsSetAsideTheOthersGoOutAndARouteArrivesInTheSameSession() {
        rig.address = phone.address
        phone.refused += ID_A
        phone.routes += RouteOffer(ID_A, "Route", "2026-11-16T10:00:00Z", "<gpx/>")
        // Held so that the session cannot be over before the route is there.
        phone.onStore = { if (it == ID_C) eventually("the route") { rig.savedRoutes.isNotEmpty() } }
        listOf(ID_A, ID_B, ID_C).forEach(rig::walk)
        // The outbox goes by the time of the file, then by id; the files are of the same moment or in order.
        handOff()
        assertEquals(listOf(ID_B, ID_C), phone.stored.sorted())
        assertEquals("set aside", 1, rig.link.outbox.asideCount())
        assertEquals(0, rig.link.outbox.queuedCount())
        assertEquals(1, rig.savedRoutes.size)
        assertTrue("the route is confirmed", phone.routes.isEmpty())
        assertEquals(1, phone.sessions.get())
    }

    @Test
    fun hostsWithAnotherKeyArePassedOver() {
        val last = wrongHost()
        val first = wrongHost()
        rig.address = last.address
        rig.found += listOf(first.address, phone.address)
        rig.walk(ID_A)
        handOff()
        assertWentOut()
        assertEquals(listOf(last.address, first.address, phone.address), rig.dialled.toList())
        assertEquals(listOf(phone.address), rig.stored.toList())
        assertEquals("the run of discovery goes on", 1, rig.count("+disc"))
        assertFalse("a wrong host was given a walk", (last.stored + first.stored).isNotEmpty())
        assertEquals("nothing counts against the walk", emptyList<String>(), rig.ledgerTexts.filter { ID_A in it })
    }
}

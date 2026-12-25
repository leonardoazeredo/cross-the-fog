package codes.madera.crossfog.watch.link

import codes.madera.crossfog.link.ItemKind
import codes.madera.crossfog.link.ItemLedger
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LinkRowValuesTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun theCountIsReadWithALinkThatDoesNotBuild() {
        val walks = UnqueuedWalks({ tmp.root }, {}, { null }, {})
        walks.put(UnqueuedWalk("a.gpx", sha256Hex(byteArrayOf(1)), ID_A, "v"))
        val link = { throw IllegalStateException("no preferences") }
        val logs = mutableListOf<String>()
        val values = readLinkRow(status = link, waitingWalks = { walks.waiting(link) }, log = { logs += it })
        assertEquals(LinkRowValues(status = null, waitingWalks = WaitingWalks(1)), values)
        assertEquals(listOf("IllegalStateException"), logs)
    }

    @Test
    fun itReadsAsPairedOnceAPhoneHasPaired() {
        PairingRig(tmp.newFolder()).use { rig ->
            val ledger = ItemLedger(MemoryLedger(), ItemKind.ACTIVITY)
            val link =
                WatchLink(
                    WatchOutbox(tmp.newFolder(), ledger, {}),
                    ledger,
                    WatchRoutes(MemoryIndex(), { _, _ -> "" }, { false }, { true }, {}, {}),
                    rig.stored,
                    { rig.hasKey },
                )

            fun paired() = readLinkRow({ link.status() }, { WaitingWalks(0) }).status?.paired
            assertEquals(false, paired())
            rig.phone(rig.openToCode().scanned()).assertPairs()
            rig.awaitState(PairingState.Paired)
            assertEquals(true, paired())
        }
    }
}

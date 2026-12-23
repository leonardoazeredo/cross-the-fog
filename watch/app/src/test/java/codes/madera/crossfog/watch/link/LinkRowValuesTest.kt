package codes.madera.crossfog.watch.link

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
}

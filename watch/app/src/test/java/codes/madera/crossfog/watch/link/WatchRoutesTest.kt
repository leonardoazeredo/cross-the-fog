package codes.madera.crossfog.watch.link

import codes.madera.crossfog.link.ItemRefusedException
import codes.madera.crossfog.link.RefusalReason
import codes.madera.crossfog.link.RouteOffer
import codes.madera.crossfog.link.SaveResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.security.MessageDigest

class WatchRoutesTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val index = MemoryIndex()
    private val written = mutableListOf<String>()
    private var failWrite: Exception? = null
    private var shaOverride: String? = null
    private var readable: (ByteArray) -> Boolean = { true }
    private val checked = mutableListOf<Int>()
    private var saves = 0
    private var onSaved: () -> Unit = {}
    private val logged = mutableListOf<String>()

    private fun sha(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun routes() =
        WatchRoutes(
            index = index,
            write = { name, bytes ->
                failWrite?.let { throw it }
                File(tmp.root, name).writeBytes(bytes)
                written += name
                shaOverride ?: sha(bytes)
            },
            fileExists = { File(tmp.root, it).isFile },
            isReadable = { bytes ->
                checked += bytes.size
                readable(bytes)
            },
            onSaved = {
                saves++
                onSaved()
            },
            log = { logged += it },
        )

    private fun offer(
        id: String = ID_A,
        gpx: String = "<gpx>one</gpx>",
    ) = RouteOffer(id, "Morning loop", "2026-03-01T09:30:00Z", gpx)

    @Test
    fun aNewRouteIsSavedAsAGpxFileAndIndexedByItsIdAndRevision() {
        val o = offer()
        assertEquals(SaveResult.SAVED, routes().save(o))
        val entry = index.get(ID_A)!!
        assertEquals(o.revision, entry.revision)
        assertEquals("<gpx>one</gpx>", File(tmp.root, entry.file).readText())
        assertTrue(entry.file.endsWith(".gpx"))
    }

    @Test
    fun theSameRevisionAgainIsAlreadyHeldAndWritesNothing() {
        val r = routes()
        r.save(offer())
        written.clear()
        assertEquals(SaveResult.ALREADY_HELD, r.save(offer()))
        assertTrue(written.isEmpty())
    }

    @Test
    fun aNewRevisionOfTheSameRouteReplacesTheFileInPlace() {
        val r = routes()
        r.save(offer())
        val first = index.get(ID_A)!!
        assertEquals(SaveResult.SAVED, r.save(offer(gpx = "<gpx>two</gpx>")))
        val second = index.get(ID_A)!!
        assertEquals(first.file, second.file)
        assertEquals("<gpx>two</gpx>", File(tmp.root, second.file).readText())
        assertEquals(offer(gpx = "<gpx>two</gpx>").revision, second.revision)
    }

    @Test
    fun aRouteWhoseFileWasDeletedIsSavedAgainEvenThoughTheIndexHasIt() {
        val r = routes()
        r.save(offer())
        File(tmp.root, index.get(ID_A)!!.file).delete()
        assertEquals(SaveResult.SAVED, r.save(offer()))
        assertTrue(File(tmp.root, index.get(ID_A)!!.file).isFile)
    }

    @Test
    fun twoRoutesKeepTwoFiles() {
        val r = routes()
        r.save(offer(ID_A, "<gpx>a</gpx>"))
        r.save(offer(ID_B, "<gpx>b</gpx>"))
        assertFalse(index.get(ID_A)!!.file == index.get(ID_B)!!.file)
    }

    @Test
    fun aFailedWriteIsAnErrorAndLeavesTheIndexAlone() {
        val r = routes()
        r.save(offer())
        failWrite = IOException("disk full")
        assertThrows(IOException::class.java) { r.save(offer(gpx = "<gpx>two</gpx>")) }
        assertEquals(offer().revision, index.get(ID_A)!!.revision)
    }

    @Test
    fun aWriteThatReportsAnotherHashThanTheRevisionIsAnErrorAndIsNotIndexed() {
        shaOverride = "0".repeat(64)
        assertThrows(IOException::class.java) { routes().save(offer()) }
        assertEquals(null, index.get(ID_A))
    }

    @Test
    fun aWriteThatReportsNoHashIsAnError() {
        val r =
            WatchRoutes(index, { _, _ -> null }, { false }, { true }, {}, {})
        assertThrows(IOException::class.java) { r.save(offer()) }
        assertEquals(null, index.get(ID_A))
    }

    /** An open list of routes reads the files again then. */
    @Test
    fun eachRouteThatWasWrittenIsToldOnceItIsHeldAndNoOther() {
        val r = routes()
        onSaved = { assertEquals(offer().revision, index.get(ID_A)?.revision) }
        r.save(offer())
        assertEquals(1, saves)
        r.save(offer())
        assertEquals("held already", 1, saves)
        readable = { false }
        assertThrows(ItemRefusedException::class.java) { r.save(offer(ID_B)) }
        readable = { true }
        failWrite = IOException("disk full")
        assertThrows(IOException::class.java) { r.save(offer(ID_B)) }
        assertEquals("not written", 1, saves)
    }

    @Test
    fun aRouteIsSavedWhateverComesOfTellingIt() {
        onSaved = { throw IllegalStateException() }
        assertEquals(SaveResult.SAVED, routes().save(offer()))
        assertEquals(offer().revision, index.get(ID_A)!!.revision)
        assertEquals(listOf("IllegalStateException"), logged)
    }

    @Test
    fun theFileNameNeverComesFromThePeersText() {
        val o = RouteOffer(ID_A, "../../etc/passwd", "2026-03-01T09:30:00Z", "<gpx>x</gpx>")
        routes().save(o)
        assertEquals("route-$ID_A.gpx", index.get(ID_A)!!.file)
    }

    @Test
    fun aRouteTheWatchCannotReadIsRefusedForItsContentAndNothingIsWrittenOrIndexed() {
        readable = { false }
        val e = assertThrows(ItemRefusedException::class.java) { routes().save(offer()) }
        assertEquals(RefusalReason.UNREADABLE, e.reason)
        assertTrue(written.isEmpty())
        assertEquals(null, index.get(ID_A))
    }

    @Test
    fun aNewRevisionThatCannotBeReadLeavesTheRouteHeldAsItWas() {
        val r = routes()
        r.save(offer())
        readable = { false }
        assertThrows(ItemRefusedException::class.java) { r.save(offer(gpx = "<gpx>two</gpx>")) }
        assertEquals(offer().revision, index.get(ID_A)!!.revision)
        assertEquals("<gpx>one</gpx>", File(tmp.root, index.get(ID_A)!!.file).readText())
    }

    @Test
    fun aRouteAlreadyHeldIsNotReadAgain() {
        val r = routes()
        r.save(offer())
        checked.clear()
        r.save(offer())
        assertTrue(checked.isEmpty())
    }

    @Test
    fun aCheckThatCannotRunIsNotARefusal() {
        readable = { throw IOException("no space for the check") }
        assertThrows(IOException::class.java) { routes().save(offer()) }
        assertTrue(written.isEmpty())
    }
}

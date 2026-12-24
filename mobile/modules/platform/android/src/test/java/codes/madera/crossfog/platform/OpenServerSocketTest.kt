package codes.madera.crossfog.platform

import codes.madera.crossfog.link.Clock
import codes.madera.crossfog.link.spkiHash
import java.io.File
import java.io.IOException
import java.net.BindException
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.SocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import javax.crypto.spec.SecretKeySpec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** The listening socket as the app opens it, and [PhoneListening] with the parts it has in the app. */
class OpenServerSocketTest {
  @get:Rule val tmp: TemporaryFolder = TemporaryFolder()

  private val steps = mutableListOf<String>()

  private open inner class Recorded : ServerSocket() {
    override fun setReuseAddress(on: Boolean) {
      steps += "reuse $on"
      super.setReuseAddress(on)
    }

    override fun bind(endpoint: SocketAddress?, backlog: Int) {
      steps += "bind"
      super.bind(endpoint, backlog)
    }
  }

  @Test
  fun theAddressIsReusedFromBeforeTheBind() {
    openServerSocket(LOOPBACK, 0, ::Recorded).close()
    assertEquals(listOf("reuse true", "bind"), steps)
  }

  @Test
  fun itIsBoundToThatAddressOnly() {
    openServerSocket(LOOPBACK, 0).use { assertEquals(LOOPBACK, it.inetAddress) }
  }

  @Test
  fun aPortThatIsTakenIsABindException() {
    openServerSocket(LOOPBACK, 0).use { first ->
      assertThrows(BindException::class.java) { openServerSocket(LOOPBACK, first.localPort) }
    }
  }

  /** As when a session is still ending beside the next start. */
  @Test
  fun thePortOfAListenerThatIsClosedIsFreeWhileAConnectionOfItsStillStands() {
    val first = openServerSocket(LOOPBACK, 0)
    LoopbackSocket().use { host ->
      host.connect(InetSocketAddress(LOOPBACK, first.localPort), 0)
      first.accept().use {
        first.close()
        openServerSocket(LOOPBACK, first.localPort).close()
      }
    }
  }

  @Test
  fun aBindThatFailsLeavesNothingOpenAndItsOwnErrorGoesOut() {
    val why = IOException("no bind")
    val socket = object : ServerSocket() {
      override fun bind(endpoint: SocketAddress?, backlog: Int) = throw why

      override fun close() {
        super.close()
        throw IllegalStateException("nor a close")
      }
    }
    assertSame(why, assertThrows(IOException::class.java) { openServerSocket(LOOPBACK, 0) { socket } })
    assertTrue(socket.isClosed)
  }

  @Test
  fun withTheAppsOwnPartsItListensAndStops() {
    val ports = CopyOnWriteArrayList<Int>()
    val logged = CopyOnWriteArrayList<String>()
    val key = SecretKeySpec(ByteArray(32) { 7 }, "AES")
    val link = PhoneLink(
      staging = StagingStore(File(tmp.root, "staging"), key, StoreKind.STAGING, {}),
      outbox = StagingStore(File(tmp.root, "outbox"), key, StoreKind.OUTBOX, {}),
      linkDir = File(tmp.root, "link"),
      syncDir = {},
      identity = noIdentity(),
      log = {},
      emit = { _, _ -> },
    )
    link.pins.put(PairingKeys.watch.spkiHash())
    val clock: Clock = TestClock()
    val listening = PhoneListening({ link }, { PairingKeys.phone }, { _, port, _ -> ports += port; AutoCloseable {} }, clock, logged::add)
    listening.addressIs(LOOPBACK as Inet4Address)
    listening.cameToFront()
    eventually("the announcement") { ports.size == 1 }
    WatchEnd(connect(ports.single())).use { it.hangUp() }
    val worker = Thread.getAllStackTraces().keys.single { it.name == "link-listening" }
    assertTrue("it would keep the process alive", worker.isDaemon)
    listening.left()
    // The connects free a close that the macOS kernel holds up, as LoopbackServer does.
    eventually("the end of the worker") { runCatching { connect(ports.single()).close() }.let { !worker.isAlive } }
    assertEquals("listening: off, left", logged.last { it.startsWith("listening: ") })
    PhoneEnd.noLinkThreads()
  }

  private fun connect(port: Int) = LoopbackSocket().apply { connect(InetSocketAddress(LOOPBACK, port), 1_000) }
}

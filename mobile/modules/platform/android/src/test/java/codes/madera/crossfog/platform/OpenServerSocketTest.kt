package codes.madera.crossfog.platform

import codes.madera.crossfog.link.ActivityOffer
import codes.madera.crossfog.link.Clock
import codes.madera.crossfog.link.PhoneService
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

private const val WALK = "0b6b7a6e-4a53-4d6e-9a53-1f3f1d3a0003"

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
    val watch = WatchStores()
    watch.walks += ActivityOffer(WALK, null, "1", "<gpx/>")
    val logged = CopyOnWriteArrayList<String>()
    val here = object : WifiPlace {
      override val address = LOOPBACK as Inet4Address

      override fun announce(port: Int, onFailed: () -> Unit) = AutoCloseable {}.also { ports += port }
    }
    val watchWifi: WatchWifi = { tell -> AutoCloseable {}.also { tell(here) } }
    val stores = LinkStores({ tmp.root }, { SecretKeySpec(ByteArray(32) { 7 }, "AES") }, StagingStores(), syncDir = {})
    lateinit var link: PhoneLink
    val clock: Clock = TestClock()
    val listening = PhoneListening({ link }, { PairingKeys.phone }, watchWifi, clock, logged::add)
    link = phoneLinkFor(stores, noIdentity(), listening, {}) { _, _ -> }
    link.pins.put(PairingKeys.watch.spkiHash())
    listening.cameToFront()
    val worker = try {
      eventually("the announcement") { ports.size == 1 }
      assertEquals("the address it was given and no other", LOOPBACK, listening.server!!.inetAddress)
      // Another program on this machine may have the port.
      assertTrue("the port both apps know", ports.single() == PhoneService.PORT || "listening: port taken" in logged)
      WatchEnd(connect(ports.single()), watch).use {
        eventually("the confirmed walk") { watch.walks.isEmpty() }
        it.hangUp()
      }
      assertTrue("the walk is stored", File(tmp.root, "staging/$WALK.bin").exists())
      Thread.getAllStackTraces().keys.single { it.name == "link-listening" }
    } finally {
      // Also when the test has failed: the next one would find this listener's threads.
      listening.left()
    }
    assertTrue("it would keep the process alive", worker.isDaemon)
    // The connects free a close that the macOS kernel holds up, as LoopbackServer does.
    eventually("the end of the worker") { runCatching { connect(ports.single()).close() }.let { !worker.isAlive } }
    assertEquals("listening: off, left", logged.last { it.startsWith("listening: ") })
    PhoneEnd.noLinkThreads()
  }

  private fun connect(port: Int) = LoopbackSocket().apply { connect(InetSocketAddress(LOOPBACK, port), 1_000) }
}

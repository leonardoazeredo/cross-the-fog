package codes.madera.crossfog.platform

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import codes.madera.crossfog.link.PhoneService
import java.io.File
import java.net.ConnectException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CopyOnWriteArraySet
import javax.crypto.spec.SecretKeySpec
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The parts of [PhoneListening] that only Android has, on the Wi-Fi the device is on; without one every test is skipped. A
 * failure names no address and no network.
 */
@RunWith(AndroidJUnit4::class)
class PhoneWifiTest {
  private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
  private val dir = File(context.filesDir, "phone-wifi-test")
  private val alias = "crossfog.link.test.phone-wifi"
  private val opened = CopyOnWriteArrayList<AutoCloseable>()
  private val told = CopyOnWriteArrayList<WifiPlace?>()

  @Before
  fun wifi() {
    // The key and the folder below are deleted, which must never be the app's own.
    check(context.packageName.endsWith(".test")) { "not the test package" }
    assumeTrue("the device has no address on Wi-Fi", within(10) { wifiAddresses().isNotEmpty() })
    opened += watchPhoneWifi(context) { told += it }
    assertTrue("no address is told", within(10) { told.lastOrNull() != null })
    assertTrue("the address that is told is not on Wi-Fi", told.last()!!.address in wifiAddresses())
  }

  /**
   * The device's own addresses on Wi-Fi, from Android's list of networks: neither the skip nor the address that is expected
   * may come from the code that is tested. One that the device gave itself, for want of another, is none.
   */
  private fun wifiAddresses(): List<InetAddress> {
    val manager = context.getSystemService(ConnectivityManager::class.java)
    @Suppress("DEPRECATION") // The other way to all networks is the callback, which is what is tested.
    val networks = manager.allNetworks.toList()
    return networks
      .filter { manager.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true }
      .flatMap { manager.getLinkProperties(it)?.linkAddresses.orEmpty() }
      .map { it.address }
      .filter { it is Inet4Address && !it.isLinkLocalAddress }
  }

  @After
  fun clean() {
    opened.asReversed().forEach { it.close() }
    dir.deleteRecursively()
    KeystoreIdentity.delete(alias)
  }

  private fun within(seconds: Int, condition: () -> Boolean): Boolean {
    val until = ElapsedClock.nowMillis() + seconds * 1_000L
    while (!condition()) {
      if (ElapsedClock.nowMillis() > until) return false
      Thread.sleep(20)
    }
    return true
  }

  private fun connect(address: InetAddress, port: Int) = Socket().use { it.connect(InetSocketAddress(address, port), 2_000) }

  @Test
  fun aPairedPhoneListensOnItsWifiAddressOnlyAndNoLongerOnceTheAppHasLeft() {
    val logged = CopyOnWriteArrayList<String>()
    val identity = LinkIdentity(
      { KeystoreIdentity.exists(alias) },
      load = { KeystoreIdentity.load(alias) },
      make = { error("no key is made here") },
      replace = { error("no key is made here") },
    )
    KeystoreIdentity.loadOrCreate(alias)
    lateinit var link: PhoneLink
    val listening = PhoneListening({ link }, identity.load, { tell -> watchPhoneWifi(context, tell) }, ElapsedClock, logged::add)
    // Not the app's key maker: nothing here is to touch the key of the app's own stores.
    val stores = LinkStores({ dir }, { SecretKeySpec(ByteArray(32) { 7 }, "AES") }, StagingStores())
    link = phoneLinkFor(stores, identity, listening, logged::add) { _, _ -> }
    link.pins.put(ByteArray(32) { 1 })
    listening.cameToFront()
    opened += AutoCloseable { listening.left() }
    assertTrue("it does not listen: $logged", within(20) { "listening: on" in logged })

    val server = listening.server!!
    val port = server.localPort
    val here = server.inetAddress
    assertTrue("another address than the one on Wi-Fi", here in wifiAddresses())
    connect(here, port)
    assertThrows(ConnectException::class.java) { connect(InetAddress.getByName("127.0.0.1"), port) }

    listening.left()
    assertTrue("it goes on: $logged", within(20) { "listening: off, left" in logged })
    assertThrows(ConnectException::class.java) { connect(here, port) }
    val expected = setOf("listening: off, no Wi-Fi", "listening: port taken", "listening: on", "listening: off, left")
    assertEquals("a line of a failure", emptyList<String>(), logged.filter { it.startsWith("listening: ") && it !in expected })
  }

  /**
   * Some emulators carry no multicast, and then nothing is found: that says nothing of the app. The network must have no
   * other phone with the app open.
   */
  @Test
  fun theAnnouncementIsFoundOnTheNetworkAndIsGoneOnceItIsTakenBack() {
    val found = CopyOnWriteArraySet<String>()
    val nsd = context.getSystemService(NsdManager::class.java)
    val search = object : NsdManager.DiscoveryListener {
      override fun onServiceFound(serviceInfo: NsdServiceInfo) {
        found += serviceInfo.serviceName
      }

      override fun onServiceLost(serviceInfo: NsdServiceInfo) {
        found -= serviceInfo.serviceName
      }

      override fun onDiscoveryStarted(serviceType: String) = Unit

      override fun onDiscoveryStopped(serviceType: String) = Unit

      override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) = Unit

      override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) = Unit
    }
    nsd.discoverServices(PhoneService.TYPE, NsdManager.PROTOCOL_DNS_SD, search)
    opened += AutoCloseable { nsd.stopServiceDiscovery(search) }
    val failed = CopyOnWriteArrayList<Unit>()
    val announcement = told.last()!!.announce(PhoneService.PORT) { failed += Unit }
    var isOut = true
    opened += AutoCloseable { if (isOut) announcement.close() }
    val seen = within(20) { found.isNotEmpty() }
    assertEquals("the registration failed", 0, failed.size)
    assumeTrue("the device does not hear its own announcement", seen)
    announcement.close()
    isOut = false
    assertTrue("it is still announced", within(20) { found.isEmpty() })
  }
}

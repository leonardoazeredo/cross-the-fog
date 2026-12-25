package codes.madera.crossfog.platform

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import codes.madera.crossfog.link.PhoneService
import java.net.Inet4Address

// The parts of PhoneListening that only Android has. What can be decided without it is in WifiPlaces and there.

/** [WatchWifi] over Android's callback. It only looks: it asks for no network, and turns no Wi-Fi on. */
internal fun watchPhoneWifi(context: Context, tell: (WifiPlace?) -> Unit): AutoCloseable {
  val manager = checkNotNull(context.getSystemService(ConnectivityManager::class.java)) { "no connectivity service" }
  val places = WifiPlaces<Network>({ network, address -> PlaceOnNetwork(context, network, address) }, tell)
  val callback = object : ConnectivityManager.NetworkCallback() {
    // It follows each onAvailable. Asking for the properties in there would be a race.
    override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) =
      places.addressesAre(network, linkProperties.linkAddresses.map { it.address })

    override fun onLost(network: Network) = places.lost(network)
  }
  // Without a word on the internet, since a router that has none will do.
  manager.registerNetworkCallback(NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI).build(), callback)
  return AutoCloseable { manager.unregisterNetworkCallback(callback) }
}

private class PlaceOnNetwork(
  private val context: Context,
  private val network: Network,
  override val address: Inet4Address,
) : WifiPlace {
  override fun announce(port: Int, onFailed: () -> Unit): AutoCloseable {
    val service = NsdServiceInfo()
    service.serviceName = PhoneService.NAME
    service.serviceType = PhoneService.TYPE
    service.port = port
    // Older versions announce on every network the phone is on. Nobody can connect there: the socket has this address.
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) service.network = network
    val nsd = checkNotNull(context.getSystemService(NsdManager::class.java)) { "no discovery service" }
    val wifi = checkNotNull(context.getSystemService(WifiManager::class.java)) { "no Wi-Fi service" }
    // Without it the phone may not hear the watch's search: Android 12 and older leave that to the app.
    val multicast = wifi.createMulticastLock(PhoneService.NAME)
    multicast.setReferenceCounted(false)
    multicast.acquire()
    try {
      return Announcement(nsd, multicast, onFailed).also { nsd.registerService(service, NsdManager.PROTOCOL_DNS_SD, it) }
    } catch (t: Throwable) {
      multicast.release()
      throw t
    }
  }
}

/** Android calls the listener's functions on a thread of its own. */
private class Announcement(
  private val nsd: NsdManager,
  private val multicast: WifiManager.MulticastLock,
  private val onFailed: () -> Unit,
) : NsdManager.RegistrationListener, AutoCloseable {
  @Volatile private var failed = false

  override fun onRegistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
    failed = true
    onFailed()
  }

  override fun onServiceRegistered(serviceInfo: NsdServiceInfo) = Unit

  override fun onServiceUnregistered(serviceInfo: NsdServiceInfo) = Unit

  override fun onUnregistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) = Unit

  override fun close() {
    try {
      // Android has forgotten one that failed, and older versions throw at its name.
      if (!failed) nsd.unregisterService(this)
    } finally {
      multicast.release()
    }
  }
}

package codes.madera.crossfog.platform

import codes.madera.crossfog.link.ownAddress
import java.net.Inet4Address
import java.net.InetAddress

/**
 * Picks the phone's one [WifiPlace] from what Android says of its Wi-Fi networks, of which there can be two at a time. The
 * one that was told stays for as long as its network has its address: a listener is not moved for a second network, or for
 * another order of the addresses. [N] is Android's `Network`, which no JVM test can make. Android makes all the calls of
 * one callback on one thread, so there is no lock.
 *
 * @param tell must return at once and not throw: it is called on that thread.
 */
internal class WifiPlaces<N : Any>(
  private val placeOn: (network: N, address: Inet4Address) -> WifiPlace,
  private val tell: (WifiPlace?) -> Unit,
) {
  private class Told<N>(val network: N, val place: WifiPlace)

  /** In the order they came, so that the first one is taken. */
  private val networks = LinkedHashMap<N, List<InetAddress>>()
  private var told: Told<N>? = null

  /** The addresses the phone has on [network] now. */
  fun addressesAre(network: N, addresses: List<InetAddress>) {
    networks[network] = addresses
    choose()
  }

  fun lost(network: N) {
    networks.remove(network)
    choose()
  }

  private fun choose() {
    val old = told
    if (old != null && old.place.address in networks[old.network].orEmpty()) return
    val new = networks.firstNotNullOfOrNull { (network, addresses) ->
      ownAddress(addresses)?.let { Told(network, placeOn(network, it)) }
    }
    told = new
    if (old != null || new != null) tell(new?.place)
  }
}

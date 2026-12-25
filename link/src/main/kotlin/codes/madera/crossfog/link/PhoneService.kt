package codes.madera.crossfog.link

import java.net.Inet4Address
import java.net.InetAddress

/**
 * How the watch finds the phone on the Wi-Fi network they share: the phone announces this service while it listens. The
 * two apps can be of different versions, so a change here parts them.
 */
object PhoneService {
  /**
   * What the phone listens on when it can, so that the address a watch has stored still holds after the phone's app was
   * opened anew. The announcement carries the port in use, which is another one when this one is taken.
   */
  const val PORT = 61_471

  const val TYPE = "_crossfog._tcp"

  /** Only [TYPE] is to be looked for: Android renames a second service with the same name. */
  const val NAME = "crossfog"
}

/** The first address another device on the network can reach. IPv4 only, as the pairing code has room for nothing else. */
fun ownAddress(addresses: List<InetAddress>): Inet4Address? =
  addresses.filterIsInstance<Inet4Address>().firstOrNull {
    !it.isLoopbackAddress && !it.isLinkLocalAddress && !it.isAnyLocalAddress
  }

package codes.madera.crossfog.platform

import java.net.Inet4Address
import java.net.InetAddress
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Test

/** A network is a letter here, and each address that is told is from a range for documentation. */
class WifiPlacesTest {
  private data class On(val network: String, val address: String)

  private class Place(val network: String, override val address: Inet4Address) : WifiPlace {
    override fun announce(port: Int, onFailed: () -> Unit) = error("nobody listens here")
  }

  private val told = mutableListOf<WifiPlace?>()
  private val places = WifiPlaces<String>(::Place) { told += it }

  private fun said() = told.map { it?.let { place -> On((place as Place).network, place.address.hostAddress!!) } }

  private fun on(network: String, vararg addresses: String) = places.addressesAre(network, addresses.map(InetAddress::getByName))

  private val home = On("a", "192.0.2.7")

  @Test
  fun theFirstAddressAnotherDeviceCanReachIsToldWithItsNetwork() {
    on("a", "fe80::7")
    on("a", "fe80::7", "2001:db8::7", "169.254.3.4")
    assertEquals(emptyList<Any?>(), said())
    on("a", "fe80::7", "192.0.2.7", "192.0.2.8")
    assertEquals(listOf(home), said())
  }

  @Test
  fun anAddressStaysForAsLongAsItsNetworkHasIt() {
    on("a", "192.0.2.7")
    on("a", "192.0.2.7")
    on("a", "192.0.2.8", "192.0.2.7", "2001:db8::7")
    on("b", "198.51.100.7")
    places.lost("b")
    assertEquals(listOf(home), said())
  }

  @Test
  fun anotherAddressOnTheNetworkIsTold() {
    on("a", "192.0.2.7")
    on("a", "192.0.2.8")
    assertEquals(listOf(home, On("a", "192.0.2.8")), said())
  }

  @Test
  fun anAddressThatIsGoneIsToldOnceAndTheSameOneAfterItIsAnother() {
    on("a", "192.0.2.7")
    on("a", "fe80::7")
    on("a")
    places.lost("a")
    assertEquals(listOf(home, null), said())
    on("a", "192.0.2.7")
    assertEquals(listOf(home, null, home), said())
    assertNotSame(told.first(), told.last())
  }

  @Test
  fun theSameAddressOnAnotherNetworkIsAnotherPlace() {
    on("a", "192.0.2.7")
    on("b", "192.0.2.7")
    places.lost("a")
    assertEquals(listOf(home, On("b", "192.0.2.7")), said())
  }

  @Test
  fun aSecondNetworkTakesOverFromOneThatIsLostOrHasNoAddressAnyMore() {
    on("a", "192.0.2.7")
    on("b", "198.51.100.7")
    on("a", "fe80::7")
    assertEquals(listOf(home, On("b", "198.51.100.7")), said())
    on("a", "192.0.2.7")
    places.lost("b")
    assertEquals(listOf(home, On("b", "198.51.100.7"), home), said())
  }

  @Test
  fun aNetworkThatWasNeverToldIsNoNewsWhenItIsLost() {
    on("a", "fe80::7")
    places.lost("a")
    places.lost("b")
    assertEquals(emptyList<Any?>(), said())
  }
}

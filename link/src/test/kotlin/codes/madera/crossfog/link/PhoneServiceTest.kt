package codes.madera.crossfog.link

import java.net.InetAddress
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** The addresses are from the ranges for documentation. */
class PhoneServiceTest {
  private fun ip(text: String): InetAddress = InetAddress.getByName(text)

  private val own = ip("192.0.2.7")
  private val other = ip("192.0.2.8")

  @Test
  fun theFirstIpv4AddressAnotherDeviceCanReachIsTaken() {
    assertEquals(own, ownAddress(listOf(own, other)))
    assertEquals(other, ownAddress(listOf(ip("2001:db8::7"), other, own)))
  }

  @Test
  fun anAddressNoOtherDeviceCanReachIsPassedOver() {
    for (text in listOf("127.0.0.1", "169.254.3.4", "0.0.0.0", "2001:db8::7", "fe80::7")) {
      assertNull(text, ownAddress(listOf(ip(text))))
      assertEquals(text, own, ownAddress(listOf(ip(text), own)))
    }
    assertNull(ownAddress(emptyList()))
  }

  /** The other app can be an older one, which still looks for these. */
  @Test
  fun theServiceIsTheOneBothAppsKnow() {
    assertEquals(61_471, PhoneService.PORT)
    assertEquals("_crossfog._tcp", PhoneService.TYPE)
    assertEquals("crossfog", PhoneService.NAME)
  }
}

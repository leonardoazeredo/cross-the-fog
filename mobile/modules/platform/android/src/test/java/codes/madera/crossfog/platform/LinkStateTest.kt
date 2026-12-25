package codes.madera.crossfog.platform

import codes.madera.crossfog.link.PinStore
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class LinkStateTest {
  private class Pins(var pin: ByteArray? = null) : PinStore {
    override fun get() = pin?.copyOf()

    override fun put(pin: ByteArray) {
      this.pin = pin.copyOf()
    }

    override fun clear() {
      pin = null
    }

    override fun clearIfStale(keyIsGone: () -> Boolean) = keyIsGone().also { if (it) clear() }
  }

  private val hash = ByteArray(32) { it.toByte() }

  @Test
  fun withoutAPinTheLinkIsNotPairedAndNotReachable() {
    val status = LinkState(Pins()).status()
    assertFalse(status.paired)
    assertFalse(status.reachable)
  }

  @Test
  fun withAPinTheLinkIsPairedButStillNotReachable() {
    val status = LinkState(Pins(hash)).status()
    assertTrue(status.paired)
    assertFalse(status.reachable)
  }

  @Test
  fun aPinWhoseIdentityIsGoneIsNotPairedAndIsCleared() {
    val pins = Pins(hash)
    val state = LinkState(pins, identityPresent = { false })
    assertFalse(state.status().paired)
    assertNull(pins.pin)
  }

  @Test
  fun aPinWithItsIdentityIsPaired() {
    assertTrue(LinkState(Pins(hash), identityPresent = { true }).status().paired)
  }

  @Test
  fun anIdentityThatCannotBeCheckedKeepsThePinButReportsNotPaired() {
    val pins = Pins(hash)
    val state = LinkState(pins, identityPresent = { throw java.security.KeyStoreException("busy") })
    assertFalse(state.status().paired)
    assertTrue(pins.pin != null)
  }

  @Test
  fun unpairingAnnouncesTheNewStatus() {
    val seen = mutableListOf<Pair<Boolean, Boolean>>()
    val state = LinkState(Pins(hash), onChange = { seen += it.paired to it.reachable })
    state.unpair()
    assertEquals(listOf(false to false), seen)
  }

  /** Unpairs with a clear that throws, once it has removed the pin or before that; returns what was told, in order. */
  private fun toldByAFailedUnpair(removes: Boolean): List<String> {
    val told = mutableListOf<String>()
    val pins = Pins(hash)
    val state = LinkState(
      pins,
      onChange = { told += if (it.paired) "paired" else "not paired" },
      clearPin = {
        if (removes) pins.clear()
        told += "clear"
        throw java.io.IOException("cannot delete the pin")
      },
      onUnpair = { told += "unpair" },
    )
    assertThrows(java.io.IOException::class.java) { state.unpair() }
    return told
  }

  @Test
  fun anUnpairWhoseClearFailsThrowsAndAnnouncesWhatIsStored() {
    assertEquals(listOf("clear", "unpair", "paired"), toldByAFailedUnpair(removes = false))
    assertEquals(listOf("clear", "unpair", "not paired"), toldByAFailedUnpair(removes = true))
  }

  @Test
  fun anUnpairIsToldOnceThePinIsGone() {
    val pins = Pins(hash)
    val left = mutableListOf<ByteArray?>()
    LinkState(pins, onUnpair = { left += pins.pin }).unpair()
    assertEquals(listOf<ByteArray?>(null), left)
  }

  @Test
  fun aStatusAndAnAnnouncementTellOfNoUnpair() {
    var unpairs = 0
    val state = LinkState(Pins(hash), identityPresent = { false }, onUnpair = { unpairs++ })
    state.status()
    state.announce()
    assertEquals(0, unpairs)
  }

  // The look with three answers.

  @Test
  fun aLookGivesThePinThatIsStored() {
    val look = LinkState(Pins(hash)).look()
    assertArrayEquals(hash, (look as PairedLook.Paired).pin)
  }

  @Test
  fun aLookFindsNoPairingWithoutAPinOrWithoutItsKeyAndClearsNothing() {
    val seen = mutableListOf<Boolean>()
    val pins = Pins(hash)
    assertEquals(PairedLook.NotPaired, LinkState(Pins()).look())
    assertEquals(PairedLook.NotPaired, LinkState(pins, identityPresent = { false }, onChange = { seen += it.paired }).look())
    assertTrue(pins.pin != null)
    assertTrue(seen.isEmpty())
  }

  @Test
  fun aLookAtAPinOrAKeyThatThrowsCannotTellAndClearsNothing() {
    val pins = Pins(hash)
    val broken = object : PinStore by Pins() {
      override fun get() = throw java.io.IOException("gone")
    }
    val busy = LinkState(pins, identityPresent = { throw java.security.KeyStoreException("busy") })
    assertTrue((LinkState(broken).look() as PairedLook.CannotTell).why is java.io.IOException)
    assertTrue((busy.look() as PairedLook.CannotTell).why is java.security.KeyStoreException)
    assertTrue(pins.pin != null)
  }

  @Test
  fun aPinClearedBecauseItsIdentityIsGoneIsAnnouncedOnce() {
    val seen = mutableListOf<Boolean>()
    val state = LinkState(Pins(hash), identityPresent = { false }, onChange = { seen += it.paired })
    state.status()
    state.status()
    assertEquals(listOf(false), seen)
  }

  @Test
  fun aStatusThatChangesNothingAnnouncesNothing() {
    val seen = mutableListOf<Boolean>()
    LinkState(Pins(hash), onChange = { seen += it.paired }).status()
    LinkState(Pins(), onChange = { seen += it.paired }).status()
    assertTrue(seen.isEmpty())
  }

  @Test
  fun unpairingRemovesThePinAndIsIdempotent() {
    val pins = Pins(hash)
    val state = LinkState(pins)
    state.unpair()
    assertNull(pins.pin)
    state.unpair()
    assertFalse(state.status().paired)
  }

  @Test
  fun aPinStoreThatCannotBeReadMeansNotPaired() {
    val broken = object : PinStore {
      override fun get(): ByteArray? = throw java.io.IOException("gone")

      override fun put(pin: ByteArray) = Unit

      override fun clear() = Unit

      override fun clearIfStale(keyIsGone: () -> Boolean) = false
    }
    assertFalse(LinkState(broken).status().paired)
  }
}

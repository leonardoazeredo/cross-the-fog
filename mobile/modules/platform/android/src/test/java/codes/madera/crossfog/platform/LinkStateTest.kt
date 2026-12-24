package codes.madera.crossfog.platform

import codes.madera.crossfog.link.PinStore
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

  @Test
  fun anUnpairWhoseClearFailsThrowsAndAnnouncesNothing() {
    val seen = mutableListOf<Boolean>()
    val stuck = object : PinStore by Pins(hash) {
      override fun clear() = throw java.io.IOException("cannot delete the pin")
    }
    assertThrows(java.io.IOException::class.java) { LinkState(stuck, onChange = { seen += it.paired }).unpair() }
    assertTrue(seen.isEmpty())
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

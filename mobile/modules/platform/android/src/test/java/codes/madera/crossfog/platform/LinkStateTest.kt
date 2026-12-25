package codes.madera.crossfog.platform

import codes.madera.crossfog.link.PinStore
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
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

  private fun cannotBeRead() = object : PinStore by Pins() {
    override fun get() = throw java.io.IOException("gone")
  }

  /** The page has the last word it was told, and "not paired" would be wrong with the pin still there. */
  @Test
  fun aStatusThatCannotBeReadIsNotSaid() {
    val seen = mutableListOf<Boolean>()
    val busy = { throw java.security.KeyStoreException("busy") }
    val pins = Pins(hash)
    val failed = LinkState(pins, busy, { seen += it.paired }, clearPin = { throw java.io.IOException("cannot delete the pin") })
    assertThrows(java.io.IOException::class.java) { failed.unpair() }
    assertNull(failed.announce())
    assertNull(LinkState(cannotBeRead(), onChange = { seen += it.paired }).announce())
    assertTrue(seen.isEmpty())
    assertTrue(pins.pin != null)
  }

  /** The listener's own look can come before the clear, and nothing else would tell it that its watch is gone. */
  @Test
  fun aPinThatAnAnnouncementClearsIsToldToTheListenerAfterTheClear() {
    val pins = Pins(hash)
    val pinWhenTold = mutableListOf<Boolean>()
    val state = LinkState(pins, identityPresent = { false }, onPairing = { pinWhenTold += pins.pin != null })
    assertEquals(false, state.announce()?.paired)
    assertEquals(listOf(true, false), pinWhenTold)
  }

  /** A sync that fails once the file is gone: nothing else would tell the listener that its watch is gone. */
  @Test
  fun aPinThatAStatusClearsWithAThrowIsToldToTheListenerToo() {
    val pins = Pins(hash)
    val throwsAfterTheClear = object : PinStore by pins {
      override fun clearIfStale(keyIsGone: () -> Boolean): Boolean {
        pins.clearIfStale(keyIsGone)
        throw java.io.IOException("cannot sync the folder")
      }
    }
    val pinWhenTold = mutableListOf<Boolean>()
    val state = LinkState(throwsAfterTheClear, identityPresent = { false }, onPairing = { pinWhenTold += pins.pin != null })
    assertFalse(state.status().paired)
    assertEquals(listOf(false), pinWhenTold)
  }

  /** The second look finds nothing to correct, so the first word stays the last. */
  @Test
  fun aStatusThatCannotBeReadAgainStaysAsItWasSaid() {
    val seen = mutableListOf<Boolean>()
    var isBusy = false
    val state = LinkState(
      Pins(hash),
      identityPresent = { if (isBusy) throw java.security.KeyStoreException("busy") else true },
      onChange = {
        seen += it.paired
        isBusy = true
      },
    )
    assertEquals(true, state.announce()?.paired)
    assertEquals(listOf(true), seen)
  }

  /** With the key gone the pin is a pairing in name only, whatever becomes of the clear. */
  @Test
  fun aStalePinThatCannotBeClearedIsNotPaired() {
    val seen = mutableListOf<Boolean>()
    val pins = object : PinStore by Pins(hash) {
      override fun clearIfStale(keyIsGone: () -> Boolean): Boolean {
        if (keyIsGone()) throw java.io.IOException("cannot delete the pin")
        return false
      }
    }
    LinkState(pins, identityPresent = { false }, onChange = { seen += it.paired }).announce()
    assertEquals(listOf(false), seen)
    // The key was gone once and then could not be asked for: that is no answer.
    var asks = 0
    val unsure = { if (asks++ == 0) false else throw java.security.KeyStoreException("busy") }
    assertNull(LinkState(pins, unsure, { seen += it.paired }).announce())
    assertEquals(listOf(false), seen)
  }

  /** The pin is stored by then, and with the note lost nothing would listen for its watch. */
  @Test
  fun aPairingIsToldWhateverBecomesOfItsAnnouncement() {
    var told = 0
    val broken = LinkState(Pins(hash), { throw OutOfMemoryError("no memory") }, onPairing = { told++ })
    assertThrows(OutOfMemoryError::class.java) { broken.announce() }
    assertEquals(1, told)
    val unread = LinkState(cannotBeRead(), onPairing = { told++ })
    unread.announce()
    assertEquals("and once more, as it could not be read", 3, told)
    val deaf = LinkState(Pins(hash), onChange = { throw IllegalStateException("torn down") }, onPairing = { told++ })
    assertThrows(IllegalStateException::class.java) { deaf.announce() }
    assertEquals(4, told)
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

  // What is made good after a look that failed.

  /** A state whose key cannot be looked at while [isBusy], and what it has told and noted. */
  private class Busy(val pins: Pins) {
    var isBusy = true
    val seen = mutableListOf<Boolean>()
    var notes = 0
    val state = LinkState(
      pins,
      identityPresent = { if (isBusy) throw java.security.KeyStoreException("busy") else true },
      onChange = { seen += it.paired },
      onPairing = { notes++ },
    )
  }

  @Test
  fun aStatusThatCouldNotBeReadIsMadeGoodOnce() {
    val busy = Busy(Pins(hash))
    busy.state.tellMissed(paired = true)
    assertTrue("nothing was missed", busy.seen.isEmpty())
    assertFalse(busy.state.status().paired)
    assertEquals("who listens has to look again", 1, busy.notes)
    busy.state.tellMissed(paired = true)
    busy.state.tellMissed(paired = true)
    assertEquals(listOf(true), busy.seen)
  }

  @Test
  fun anAnnouncementThatSaidNothingIsMadeGoodAndNotedAfterItFailed() {
    val busy = Busy(Pins(hash))
    busy.state.announce()
    assertEquals("before the look and after it", 2, busy.notes)
    busy.state.tellMissed(paired = true)
    assertEquals(listOf(true), busy.seen)
  }

  /** Who listens can look the moment it is told, on its own thread, and must find the mark there. */
  @Test
  fun whatWasMissedIsMarkedBeforeWhoListensIsTold() {
    val seen = mutableListOf<Boolean>()
    lateinit var state: LinkState
    state = LinkState(
      Pins(hash),
      identityPresent = { throw java.security.KeyStoreException("busy") },
      onChange = { seen += it.paired },
      onPairing = { state.tellMissed(paired = true) },
    )
    state.status()
    assertEquals(listOf(true), seen)
  }

  /** What was said before the look that failed may no longer be what is stored. */
  @Test
  fun anAnnouncementThatCannotReadAfterItSaidSomethingIsMadeGoodToo() {
    var isBusy = false
    val seen = mutableListOf<Boolean>()
    var notes = 0
    val state = LinkState(
      Pins(hash),
      identityPresent = { if (isBusy) throw java.security.KeyStoreException("busy") else true },
      onChange = {
        seen += it.paired
        isBusy = true
      },
      onPairing = { notes++ },
    )
    state.announce()
    assertEquals("before the first look, and after the one that failed", 2, notes)
    state.tellMissed(paired = true)
    assertEquals(listOf(true, true), seen)
  }

  @Test
  fun aLookThatFindsNoPairingKeepsWhatWasMissedForALaterOne() {
    val busy = Busy(Pins(hash))
    busy.state.status()
    busy.state.tellMissed(paired = false)
    assertTrue(busy.seen.isEmpty())
    busy.state.tellMissed(paired = true)
    assertEquals(listOf(true), busy.seen)
  }

  @Test
  fun aStatusThatWasReadLeavesNothingToMakeGood() {
    val busy = Busy(Pins(hash)).apply { isBusy = false }
    busy.state.status()
    busy.state.announce()
    busy.seen.clear()
    busy.state.tellMissed(paired = true)
    assertTrue(busy.seen.isEmpty())
  }

  /** The unpair has told the page by then, and "paired" must not come after it for good. */
  @Test
  fun anUnpairSinceTheLookIsTheLastWord() {
    val busy = Busy(Pins(hash))
    busy.state.status()
    busy.pins.clear()
    busy.state.tellMissed(paired = true)
    assertEquals(listOf(true, false), busy.seen)
  }

  // The look with three answers.

  @Test
  fun aLookGivesThePinThatIsStored() {
    val look = LinkState(Pins(hash)).look()
    assertArrayEquals(hash, (look as PairedLook.Paired).pin)
  }

  @Test
  fun aLookFindsNoPairingWithoutAPin() {
    assertEquals(PairedLook.NotPaired, LinkState(Pins()).look())
    assertEquals("whatever the key", PairedLook.NotPaired, LinkState(Pins(), identityPresent = { false }).look())
  }

  /** [LinkState.status] reads the same as "not paired", and clears the pin once it has asked twice. */
  @Test
  fun aLookAtAPinWithoutItsKeyCannotTellAndClearsNothing() {
    val seen = mutableListOf<Boolean>()
    val pins = Pins(hash)
    val look = LinkState(pins, identityPresent = { false }, onChange = { seen += it.paired }).look() as PairedLook.CannotTell
    assertTrue(look.why is java.security.UnrecoverableKeyException)
    assertTrue(pins.pin != null)
    assertTrue(seen.isEmpty())
  }

  @Test
  fun aLookAtAPinOrAKeyThatThrowsCannotTellAndClearsNothing() {
    val pins = Pins(hash)
    val unread = LinkState(cannotBeRead()).look() as PairedLook.CannotTell
    assertTrue(unread.why is java.io.IOException)
    for (why in listOf(java.security.KeyStoreException("busy"), OutOfMemoryError("no memory"))) {
      val busy = LinkState(pins, identityPresent = { throw why }).look() as PairedLook.CannotTell
      assertSame(why, busy.why)
    }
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

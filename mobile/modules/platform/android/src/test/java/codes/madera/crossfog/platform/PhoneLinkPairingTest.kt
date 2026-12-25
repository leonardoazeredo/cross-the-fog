package codes.madera.crossfog.platform

import codes.madera.crossfog.link.Identity
import codes.madera.crossfog.link.spkiHash
import java.io.File
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import javax.crypto.spec.SecretKeySpec
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeFalse
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** The pairing, the status and the pin store as [PhoneLink] joins them. */
class PhoneLinkPairingTest {
  @get:Rule val tmp: TemporaryFolder = TemporaryFolder()

  private val key = SecretKeySpec(ByteArray(32) { 7 }, "AES")
  private val said = CopyOnWriteArrayList<Any?>()

  /** What the listener is told. */
  private val heard = CopyOnWriteArrayList<String>()
  private val pin = ByteArray(32) { 1 }
  @Volatile private var hasKey = true
  @Volatile private var onEmit: () -> Unit = {}
  @Volatile private var onKey: () -> Unit = {}

  private val link: PhoneLink by lazy {
    PhoneLink(
      staging = StagingStore(File(tmp.root, "staging"), key, StoreKind.STAGING, {}),
      outbox = StagingStore(File(tmp.root, "outbox"), key, StoreKind.OUTBOX, {}),
      linkDir = File(tmp.root, "link"),
      syncDir = {},
      identity = LinkIdentity({ hasKey }, load = ::key, make = ::key, replace = ::key),
      log = {},
      onPairing = { heard += "pairing" },
      onUnpair = { heard += "unpair, pinned: ${link.pins.get() != null}" },
      emit = { name, payload ->
        assertEquals("linkStatus", name)
        said += payload["paired"]
        onEmit()
      },
    )
  }

  private fun key(): Identity {
    onKey()
    return PairingKeys.phone
  }

  private fun pair(qr: String): PairFailureKind? {
    val ended = CountDownLatch(1)
    var outcome: PairFailureKind? = null
    link.pairing.pair(qr) {
      outcome = it
      ended.countDown()
    }
    ended.within("the outcome")
    return outcome
  }

  @Test
  fun aPairingIsWhatTheStatusReads() {
    PairingWatch().use { assertNull(pair(it.qr)) }
    assertArrayEquals(PairingKeys.watch.spkiHash(), link.pins.get())
    assertTrue(link.state.status().paired)
    assertEquals(listOf(true), said.toList())
  }

  @Test
  fun theStatesUnpairEndsAPairingThatRuns() {
    onKey = { link.state.unpair() }
    PairingWatch().use { assertEquals(PairFailureKind.CANCELLED, pair(it.qr)) }
    assertNull(link.pins.get())
    assertEquals(listOf(false), said.toList())
  }

  /** The status announces a stale clear after it let go of the pin store, so a pairing can store and announce in between. */
  @Test
  fun aPairingMadeWhileAStaleClearIsAnnouncedHasTheLastWord() {
    link.pins.put(pin)
    hasKey = false
    onEmit = {
      onEmit = {}
      hasKey = true
      link.pins.put(pin)
      said += "the pairing's own event"
    }
    assertTrue(link.state.status().paired)
    assertEquals(listOf(false, "the pairing's own event", true), said.toList())
  }

  /** Of each twice: once its pin is stored, and before it is announced. Whether it is the same watch is not for the link to say. */
  @Test
  fun theListenerHearsOfEachPairingAlsoOfTheSameWatch() {
    repeat(2) { PairingWatch().use { assertNull(pair(it.qr)) } }
    assertEquals(List(2 * 2) { "pairing" }, heard.toList())
  }

  @Test
  fun theListenerHearsOfAnUnpairOnceThePinIsGoneAndApartFromThePairing() {
    link.pins.put(pin)
    link.state.unpair()
    assertEquals(listOf("unpair, pinned: false", "pairing"), heard.toList())
  }

  @Test
  fun theListenerHearsOfAnUnpairWhoseClearFails() {
    assumeFalse("root writes to any folder", System.getProperty("user.name") == "root")
    link.pins.put(pin)
    val dir = File(tmp.root, "link")
    check(dir.setWritable(false))
    try {
      assertThrows(IOException::class.java) { link.state.unpair() }
    } finally {
      dir.setWritable(true)
    }
    assertEquals(listOf("unpair, pinned: true", "pairing"), heard.toList())
    assertEquals(listOf(true), said.toList())
  }

  /** The status finds and clears a pin whose key is gone; nobody asked for an unpair. */
  @Test
  fun theListenerHearsOfAStalePinAsOfAnyChange() {
    link.pins.put(pin)
    hasKey = false
    link.state.status()
    assertEquals(listOf("pairing"), heard.toList())
  }

  /** The second event can be late too, so a fixed number of looks would not do. */
  @Test
  fun theLastEventIsTrueHoweverOftenTheStatusChangesUnderneath() {
    link.pins.put(pin)
    var changes = 5
    onEmit = {
      if (changes-- > 0) {
        if (link.pins.get() == null) link.pins.put(pin) else link.pins.clear()
      }
    }
    link.state.announce()
    assertEquals(listOf(true, false, true, false, true, false), said.toList())
    assertFalse(link.state.status().paired)
  }
}

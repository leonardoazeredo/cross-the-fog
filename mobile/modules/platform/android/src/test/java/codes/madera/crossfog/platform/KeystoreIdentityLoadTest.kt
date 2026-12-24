package codes.madera.crossfog.platform

import codes.madera.crossfog.link.spkiHash
import java.security.UnrecoverableKeyException
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * When [KeystoreIdentity.loadOrCreate] makes a key and when it does not, over a
 * [withKeystore] stand-in. Making one needs Android's own classes, so here it shows as a call of the SDK stub; the making
 * itself is in the instrumented `KeystoreIdentityTest`.
 */
class KeystoreIdentityLoadTest {
  @Test
  fun aKeystoreThatFailsMakesNoNewKey() {
    withKeystore({ throw UnrecoverableKeyException("busy") }) {
      assertThrows(UnrecoverableKeyException::class.java) { KeystoreIdentity.loadOrCreate() }
    }
  }

  @Test
  fun aKeyThatIsThereIsKeptOverTwoCalls() {
    withKeystore({ PairingKeys.phone.key }) {
      val first = KeystoreIdentity.loadOrCreate()
      val second = KeystoreIdentity.loadOrCreate()
      assertArrayEquals(first.spkiHash(), second.spkiHash())
      assertArrayEquals(first.key.encoded, second.key.encoded)
    }
  }

  @Test
  fun aKeyThatIsNotThereIsMade() {
    val e = withKeystore({ null }) { assertThrows(RuntimeException::class.java) { KeystoreIdentity.loadOrCreate() } }
    assertTrue("the stub that making a key meets on the JVM", "KeyGenParameterSpec" in e.message!!)
  }

  @Test
  fun aReplaceMakesAKeyAlsoWhereOneIsThere() {
    val e = withKeystore({ PairingKeys.phone.key }) { assertThrows(RuntimeException::class.java) { KeystoreIdentity.replace() } }
    assertTrue("the stub that making a key meets on the JVM", "KeyGenParameterSpec" in e.message!!)
  }

  @Test
  fun aLoadMakesNoKeyInPlaceOfOneThatIsNotThere() {
    val e = withKeystore({ null }) { assertThrows(IllegalStateException::class.java) { KeystoreIdentity.load() } }
    assertEquals("the link identity has no key", e.message)
  }

  @Test
  fun aLoadGivesTheKeyThatIsThere() {
    val loaded = withKeystore({ PairingKeys.phone.key }) { KeystoreIdentity.load() }
    assertArrayEquals(PairingKeys.phone.spkiHash(), loaded.spkiHash())
  }
}

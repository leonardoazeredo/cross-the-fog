package codes.madera.crossfog.platform

import codes.madera.crossfog.link.spkiHash
import java.io.InputStream
import java.io.OutputStream
import java.security.Key
import java.security.KeyStoreSpi
import java.security.Provider
import java.security.Security
import java.security.UnrecoverableKeyException
import java.security.cert.Certificate
import java.util.Collections
import java.util.Date
import java.util.Enumeration
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * When [KeystoreIdentity.loadOrCreate] makes a key, over a stand-in for the Android Keystore, which the JVM does not
 * have. Making one needs Android's own classes, so here it shows as a call of the SDK stub; the making
 * itself is in the instrumented `KeystoreIdentityTest`.
 */
class KeystoreIdentityLoadTest {
  /** Fails as Android's does: `getKey` throws, and `containsAlias` answers false as for a key that is not there. */
  private class Store(private val key: () -> Key?) : KeyStoreSpi() {
    override fun engineGetKey(alias: String?, password: CharArray?): Key? = key()

    override fun engineContainsAlias(alias: String?) = false

    override fun engineGetCertificateChain(alias: String?): Array<Certificate> = PairingKeys.phone.chain.toTypedArray()

    override fun engineLoad(stream: InputStream?, password: CharArray?) = Unit

    override fun engineStore(stream: OutputStream?, password: CharArray?) = Unit

    override fun engineGetCertificate(alias: String?): Certificate? = null

    override fun engineGetCreationDate(alias: String?): Date? = null

    override fun engineSetKeyEntry(alias: String?, key: Key?, password: CharArray?, chain: Array<out Certificate>?) = Unit

    override fun engineSetKeyEntry(alias: String?, key: ByteArray?, chain: Array<out Certificate>?) = Unit

    override fun engineSetCertificateEntry(alias: String?, cert: Certificate?) = Unit

    override fun engineDeleteEntry(alias: String?) = Unit

    override fun engineAliases(): Enumeration<String> = Collections.emptyEnumeration()

    override fun engineSize() = 0

    override fun engineIsKeyEntry(alias: String?) = false

    override fun engineIsCertificateEntry(alias: String?) = false

    override fun engineGetCertificateAlias(cert: Certificate?): String? = null
  }

  private class Keystore(key: () -> Key?) : Provider("StandInKeystoreForLoad", 1.0, "test") {
    init {
      putService(object : Service(this, "KeyStore", "AndroidKeyStore", Store::class.java.name, null, null) {
        override fun newInstance(constructorParameter: Any?): Any = Store(key)
      })
    }
  }

  private fun <T> withKeystore(key: () -> Key?, block: () -> T): T {
    val provider = Keystore(key)
    Security.addProvider(provider)
    try {
      return block()
    } finally {
      Security.removeProvider(provider.name)
    }
  }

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
}

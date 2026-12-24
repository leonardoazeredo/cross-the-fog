package codes.madera.crossfog.watch.link

import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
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
import javax.crypto.spec.SecretKeySpec

/** `exists()` over a stand-in for the Android Keystore, which the JVM does not have. */
class WatchKeystoreIdentityExistsTest {
    /** Fails as Android's does: `getKey` throws, and `containsAlias` answers false as for a key that is not there. */
    private class Store(
        private val key: () -> Key?,
    ) : KeyStoreSpi() {
        override fun engineGetKey(
            alias: String?,
            password: CharArray?,
        ): Key? = key()

        override fun engineContainsAlias(alias: String?): Boolean = runCatching { key() }.getOrNull() != null

        override fun engineLoad(
            stream: InputStream?,
            password: CharArray?,
        ) = Unit

        override fun engineStore(
            stream: OutputStream?,
            password: CharArray?,
        ) = Unit

        override fun engineGetCertificateChain(alias: String?): Array<Certificate>? = null

        override fun engineGetCertificate(alias: String?): Certificate? = null

        override fun engineGetCreationDate(alias: String?): Date? = null

        override fun engineSetKeyEntry(
            alias: String?,
            key: Key?,
            password: CharArray?,
            chain: Array<out Certificate>?,
        ) = Unit

        override fun engineSetKeyEntry(
            alias: String?,
            key: ByteArray?,
            chain: Array<out Certificate>?,
        ) = Unit

        override fun engineSetCertificateEntry(
            alias: String?,
            cert: Certificate?,
        ) = Unit

        override fun engineDeleteEntry(alias: String?) = Unit

        override fun engineAliases(): Enumeration<String> = Collections.emptyEnumeration()

        override fun engineSize(): Int = 0

        override fun engineIsKeyEntry(alias: String?): Boolean = false

        override fun engineIsCertificateEntry(alias: String?): Boolean = false

        override fun engineGetCertificateAlias(cert: Certificate?): String? = null
    }

    private class Keystore(
        key: () -> Key?,
    ) : Provider("StandInKeystore", 1.0, "test") {
        init {
            putService(
                object : Service(this, "KeyStore", "AndroidKeyStore", Store::class.java.name, null, null) {
                    override fun newInstance(constructorParameter: Any?): Any = Store(key)
                },
            )
        }
    }

    private fun <T> withKeystore(
        key: () -> Key?,
        block: () -> T,
    ): T {
        val provider = Keystore(key)
        Security.addProvider(provider)
        try {
            return block()
        } finally {
            Security.removeProvider(provider.name)
        }
    }

    @Test
    fun aKeystoreThatFailsIsNotAKeyThatIsGone() {
        withKeystore({ throw UnrecoverableKeyException("busy") }) {
            assertThrows(UnrecoverableKeyException::class.java) { WatchKeystoreIdentity.exists() }
        }
    }

    @Test
    fun aKeystoreThatAnswersSaysWhetherTheKeyIsThere() {
        assertFalse(withKeystore({ null }) { WatchKeystoreIdentity.exists() })
        assertTrue(withKeystore({ SecretKeySpec(ByteArray(32), "AES") }) { WatchKeystoreIdentity.exists() })
    }
}

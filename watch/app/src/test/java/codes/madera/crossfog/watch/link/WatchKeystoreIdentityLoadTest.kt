package codes.madera.crossfog.watch.link

import codes.madera.crossfog.link.spkiHash
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.security.Key
import java.security.KeyStore
import java.security.KeyStoreSpi
import java.security.Provider
import java.security.Security
import java.security.UnrecoverableKeyException
import java.security.cert.Certificate
import java.util.Collections
import java.util.Date
import java.util.Enumeration
import java.util.concurrent.TimeUnit

/**
 * When [WatchKeystoreIdentity.loadOrCreate] makes a key, over a stand-in for the Android Keystore, which the JVM does
 * not have. Making one needs Android's own classes, so here it shows as a call of the SDK stub; the making itself is
 * in the instrumented `WatchKeystoreIdentityTest`.
 */
class WatchKeystoreIdentityLoadTest {
    @get:Rule val tmp: TemporaryFolder = TemporaryFolder()

    /** Fails as Android's does: `getKey` throws, and `containsAlias` answers false as for a key that is not there. */
    private class Store(
        private val chain: Array<Certificate>?,
        private val key: () -> Key?,
    ) : KeyStoreSpi() {
        override fun engineGetKey(
            alias: String?,
            password: CharArray?,
        ): Key? = key()

        override fun engineContainsAlias(alias: String?): Boolean = false

        override fun engineLoad(
            stream: InputStream?,
            password: CharArray?,
        ) = Unit

        override fun engineStore(
            stream: OutputStream?,
            password: CharArray?,
        ) = Unit

        override fun engineGetCertificateChain(alias: String?): Array<Certificate>? = chain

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
        chain: Array<Certificate>?,
        key: () -> Key?,
    ) : Provider("StandInKeystoreForLoad", 1.0, "test") {
        init {
            putService(
                object : Service(this, "KeyStore", "AndroidKeyStore", Store::class.java.name, null, null) {
                    override fun newInstance(constructorParameter: Any?): Any = Store(chain, key)
                },
            )
        }
    }

    private fun <T> withKeystore(
        key: () -> Key?,
        chain: Array<Certificate>? = null,
        block: () -> T,
    ): T {
        val provider = Keystore(chain, key)
        Security.addProvider(provider)
        try {
            return block()
        } finally {
            Security.removeProvider(provider.name)
        }
    }

    /** A P-256 key made by the JDK's `keytool`, so no key is committed. */
    private fun softwareKeys(): KeyStore {
        val file = File(tmp.root, "watch.p12")
        val options =
            "-genkeypair -alias watch -dname CN=watch -keyalg EC -keysize 256 " +
                "-storetype PKCS12 -storepass changeit -keypass changeit"
        val keytool = File(System.getProperty("java.home"), "bin/keytool").path
        val command = listOf(keytool) + options.split(' ') + listOf("-keystore", file.path)
        val process = ProcessBuilder(command).redirectErrorStream(true).start()
        process.inputStream.readBytes()
        check(process.waitFor(60, TimeUnit.SECONDS) && process.exitValue() == 0) { "keytool failed" }
        return KeyStore.getInstance("PKCS12").apply { file.inputStream().use { load(it, "changeit".toCharArray()) } }
    }

    @Test
    fun aKeystoreThatFailsMakesNoNewKey() {
        withKeystore({ throw UnrecoverableKeyException("busy") }) {
            assertThrows(UnrecoverableKeyException::class.java) { WatchKeystoreIdentity.loadOrCreate() }
        }
    }

    @Test
    fun aKeyThatIsThereIsKeptOverTwoCalls() {
        val keys = softwareKeys()
        val key = keys.getKey("watch", "changeit".toCharArray())
        withKeystore({ key }, keys.getCertificateChain("watch")) {
            val first = WatchKeystoreIdentity.loadOrCreate()
            val second = WatchKeystoreIdentity.loadOrCreate()
            assertArrayEquals(first.spkiHash(), second.spkiHash())
            assertArrayEquals(first.key.encoded, second.key.encoded)
        }
    }

    @Test
    fun aKeyThatIsNotThereIsMade() {
        val e =
            withKeystore({ null }) {
                assertThrows(RuntimeException::class.java) { WatchKeystoreIdentity.loadOrCreate() }
            }
        assertTrue("the stub that making a key meets on the JVM", "KeyGenParameterSpec" in e.message!!)
    }
}

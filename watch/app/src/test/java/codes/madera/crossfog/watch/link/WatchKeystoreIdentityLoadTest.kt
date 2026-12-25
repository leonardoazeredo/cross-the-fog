package codes.madera.crossfog.watch.link

import codes.madera.crossfog.link.Identity
import codes.madera.crossfog.link.spkiHash
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.security.KeyStore
import java.security.UnrecoverableKeyException
import java.util.concurrent.TimeUnit

/**
 * When [WatchKeystoreIdentity.loadOrCreate] makes a key, that [WatchKeystoreIdentity.replace] always does and
 * [WatchKeystoreIdentity.load] never, over a [withKeystore] stand-in. Making one needs Android's own classes, so here
 * it shows as a call of the SDK stub; the making itself is in the instrumented `WatchKeystoreIdentityTest`.
 */
class WatchKeystoreIdentityLoadTest {
    @get:Rule val tmp: TemporaryFolder = TemporaryFolder()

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

    @Test
    fun aReplaceMakesAKeyAlsoWhereOneIsThere() {
        val keys = softwareKeys()
        val key = keys.getKey("watch", "changeit".toCharArray())
        val e =
            withKeystore({ key }, keys.getCertificateChain("watch")) {
                assertThrows(RuntimeException::class.java) { WatchKeystoreIdentity.replace() }
            }
        assertTrue("the stub that making a key meets on the JVM", "KeyGenParameterSpec" in e.message!!)
    }

    /** The four as a pairing gets them: one in the place of another compiles too. */
    @Test
    fun aPairingAsksForEachUnderItsOwnName() {
        val keys = softwareKeys()
        val key = keys.getKey("watch", "changeit".toCharArray())
        val chain = keys.getCertificateChain("watch")
        val identity = keystoreIdentity()

        fun assertMakes(call: () -> Identity) {
            val e = assertThrows(RuntimeException::class.java) { call() }
            assertTrue("no key was made", "KeyGenParameterSpec" in e.message!!)
        }
        withKeystore({ key }, chain) {
            assertTrue(identity.isPresent())
            assertArrayEquals(key.encoded, identity.load().key.encoded)
            assertArrayEquals(key.encoded, identity.make().key.encoded)
            assertMakes(identity.replace)
        }
        withKeystore({ null }, chain) {
            assertFalse(identity.isPresent())
            assertThrows(IllegalStateException::class.java) { identity.load() }
            assertMakes(identity.make)
        }
    }

    @Test
    fun aLoadOfAKeyThatIsNotThereThrowsAndMakesNone() {
        val chain = softwareKeys().getCertificateChain("watch")
        for (stored in listOf(null, chain)) {
            withKeystore({ null }, stored) {
                // The stub that making a key meets throws something else.
                assertThrows(IllegalStateException::class.java) { WatchKeystoreIdentity.load() }
            }
        }
    }

    @Test
    fun aLoadGivesTheKeyThatIsThere() {
        val keys = softwareKeys()
        val key = keys.getKey("watch", "changeit".toCharArray())
        withKeystore({ key }, keys.getCertificateChain("watch")) {
            assertArrayEquals(key.encoded, WatchKeystoreIdentity.load().key.encoded)
        }
    }
}

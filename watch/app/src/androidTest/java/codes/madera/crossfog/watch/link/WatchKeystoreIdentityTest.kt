package codes.madera.crossfog.watch.link

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import codes.madera.crossfog.link.spkiHash
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import javax.crypto.KeyGenerator

/** The link identity in the watch's real Keystore, under a test alias. */
class WatchKeystoreIdentityTest {
    private val alias = "crossfog.link.test.watch"

    @After
    fun cleanUp() {
        WatchKeystoreIdentity.delete(alias)
    }

    @Test
    fun anIdentityExistsFromItsFirstLoadUntilItIsDeleted() {
        assertFalse(WatchKeystoreIdentity.exists(alias))
        WatchKeystoreIdentity.loadOrCreate(alias)
        assertTrue(WatchKeystoreIdentity.exists(alias))
        WatchKeystoreIdentity.delete(alias)
        assertFalse(WatchKeystoreIdentity.exists(alias))
    }

    /** One that did not would be replaced in every pairing, or keep the watch from pairing at all. */
    @Test
    fun aSoundKeyPassesItsTrial() {
        val made = WatchKeystoreIdentity.loadOrCreate(alias).spkiHash()
        val unused = { error("not asked for") }
        val tried = LinkIdentity({ true }, { WatchKeystoreIdentity.load(alias) }, unused, unused).loadAndTry()
        assertTrue("another key", made.contentEquals(tried.spkiHash()))
    }

    private fun loadedHash() = WatchKeystoreIdentity.load(alias).spkiHash()

    @Test
    fun aReplaceMakesANewKeyInPlaceOfOneThatLoads() {
        val first = WatchKeystoreIdentity.loadOrCreate(alias).spkiHash()
        val second = WatchKeystoreIdentity.replace(alias).spkiHash()
        assertFalse("the old key is still there", first.contentEquals(second))
        assertTrue("the new key is not the one that loads", second.contentEquals(loadedHash()))
    }

    @Test
    fun aReplaceMakesAKeyWhereNoneIs() {
        val made = WatchKeystoreIdentity.replace(alias).spkiHash()
        assertTrue("the new key is not the one that loads", made.contentEquals(loadedHash()))
    }

    /** A secret key has none, as a process killed while a key pair is made leaves one on Android 10 and 11. */
    @Test
    fun aKeyWithoutACertificateIsReplacedAndOnlyByAReplace() {
        val spec =
            KeyGenParameterSpec
                .Builder(alias, KeyProperties.PURPOSE_ENCRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .build()
        KeyGenerator
            .getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
            .apply { init(spec) }
            .generateKey()
        assertTrue(WatchKeystoreIdentity.exists(alias))
        assertThrows(IllegalStateException::class.java) { WatchKeystoreIdentity.load(alias) }
        assertThrows(IllegalStateException::class.java) { WatchKeystoreIdentity.loadOrCreate(alias) }
        val made = WatchKeystoreIdentity.replace(alias).spkiHash()
        assertTrue("the new key is not the one that loads", made.contentEquals(loadedHash()))
    }
}

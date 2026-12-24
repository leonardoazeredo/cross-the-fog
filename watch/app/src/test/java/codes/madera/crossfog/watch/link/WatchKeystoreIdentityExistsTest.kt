package codes.madera.crossfog.watch.link

import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.UnrecoverableKeyException
import javax.crypto.spec.SecretKeySpec

/** `exists()` over a stand-in for the Android Keystore, which the JVM does not have. */
class WatchKeystoreIdentityExistsTest {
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

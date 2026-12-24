package codes.madera.crossfog.platform

import java.security.UnrecoverableKeyException
import javax.crypto.spec.SecretKeySpec
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** `exists()` over a stand-in for the Android Keystore, which the JVM does not have. */
class KeystoreIdentityExistsTest {
  @Test
  fun aKeystoreThatFailsIsNotAKeyThatIsGone() {
    withKeystore({ throw UnrecoverableKeyException("busy") }) {
      assertThrows(UnrecoverableKeyException::class.java) { KeystoreIdentity.exists() }
    }
  }

  @Test
  fun aKeystoreThatAnswersSaysWhetherTheKeyIsThere() {
    assertFalse(withKeystore({ null }) { KeystoreIdentity.exists() })
    assertTrue(withKeystore({ SecretKeySpec(ByteArray(32), "AES") }) { KeystoreIdentity.exists() })
  }
}

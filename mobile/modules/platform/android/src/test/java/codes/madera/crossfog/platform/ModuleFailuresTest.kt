package codes.madera.crossfog.platform

import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.system.ErrnoException
import java.security.InvalidKeyException
import java.security.KeyStoreException
import java.security.ProviderException
import java.security.UnrecoverableKeyException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Test

class ModuleFailuresTest {
  private val id = "0b6b7a6e-4a53-4d6e-9a53-1f3f1d3a0001"

  @Test
  fun aLostKeyIsKeyLost() {
    assertEquals("ERR_KEY_LOST", keyCallFailure(KeyLostException("gone")).code)
  }

  @Test
  fun onlyARefusalIsInvalidState() {
    assertEquals("ERR_INVALID_STATE", keyCallFailure(KeyRefusedException("works")).code)
    assertEquals("ERR_KEY_UNAVAILABLE", keyCallFailure(IllegalStateException("dropped")).code)
  }

  @Test
  fun aMalformedKeyIsInvalidArgument() {
    val refused = assertThrows(IllegalArgumentException::class.java) { databaseKeyFromHex("zz") }
    assertEquals("ERR_INVALID_ARGUMENT", keyCallFailure(refused).code)
  }

  @Test
  fun anArgumentRefusedElsewhereIsNotAMalformedKey() {
    val failure = keyCallFailure(IllegalArgumentException("bad"))
    assertEquals("ERR_KEY_UNAVAILABLE", failure.code)
    assertEquals("cannot reach the database key", failure.message)
  }

  @Test
  fun aFailedFolderSyncIsAStorageFailure() {
    assertEquals("ERR_STORAGE", stagingCallFailure(ErrnoException("fsync", 5))?.code)
  }

  @Test
  fun anyOtherKeyFailureIsUnavailableSoTheCallerMayRetry() {
    // The second and third are what `getKey` throws for a Keystore that fails, as it goes out when there is no key file.
    val failures =
      listOf(KeyStoreException("busy"), UnrecoverableKeyException("busy"), ProviderException("busy"), IOException("disk"), ClassCastException("x"))
    for (e in failures) {
      assertEquals(e.toString(), "ERR_KEY_UNAVAILABLE", keyCallFailure(e).code)
    }
  }

  @Test
  fun aKeyFailureNamesNoPath() {
    val failure = keyCallFailure(FileNotFoundException("/data/user/0/app/no_backup/keys/db.key.v1"))
    assertFalse(failure.message.contains("/"))
  }

  @Test
  fun aStorageFailureNamesNoPath() {
    val e = FileNotFoundException(File("/data/user/0/app/no_backup/staging", "$id.tmp").path)
    val failure = stagingCallFailure(e)!!
    assertEquals("ERR_STORAGE", failure.code)
    assertFalse(failure.message.contains(id))
    assertFalse(failure.message.contains("/"))
  }

  @Test
  fun anUnreadableItemIsUnreadable() {
    assertEquals("ERR_UNREADABLE", stagingCallFailure(UnreadableItemException())?.code)
  }

  @Test
  fun aBadFrameOrIdKeepsItsCode() {
    assertEquals("ERR_INVALID_FRAME", stagingCallFailure(FrameException("field x"))?.code)
    assertEquals("ERR_INVALID_ID", stagingCallFailure(IllegalArgumentException("id"))?.code)
  }

  @Test
  fun anUnusableStagingKeyIsOneNamedFailure() {
    for (e in listOf(UnrecoverableKeyException("alias $id"), KeyPermanentlyInvalidatedException("alias $id"))) {
      val failure = stagingCallFailure(e)!!
      assertEquals(e.toString(), "ERR_STAGING_KEY_UNUSABLE", failure.code)
      assertEquals("the staging key cannot be used", failure.message)
    }
  }

  @Test
  fun otherKeystoreFailuresAreNotAnUnusableKey() {
    for (e in listOf(KeyStoreException("busy"), InvalidKeyException("bad"))) {
      assertEquals(e.toString(), null, stagingCallFailure(e))
    }
  }

  @Test
  fun anythingElseFromTheStoreIsRethrownAsItself() {
    val bug = IllegalStateException("bug")
    assertEquals(null, stagingCallFailure(bug))
  }
}

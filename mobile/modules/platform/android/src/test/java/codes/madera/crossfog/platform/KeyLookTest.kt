package codes.madera.crossfog.platform

import java.security.ProviderException
import java.security.UnrecoverableKeyException
import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Test

/** What a look for a Keystore key that finds it, finds none or fails leads to: [presenceOf] and [findOrMakeStagingKey]. */
class KeyLookTest {
  private val key = SecretKeySpec(ByteArray(32), "AES")
  private val made = SecretKeySpec(ByteArray(32) { 1 }, "AES")
  private val steps = mutableListOf<String>()

  @Test
  fun aKeystoreThatAnswersSaysWhichHalvesAreThere() {
    assertEquals(KeyState.EXISTING, presenceOf(file = true) { key })
    assertEquals("a file with no key", KeyState.LOST, presenceOf(file = true) { null })
    assertEquals("a key with no file", KeyState.LOST, presenceOf(file = false) { key })
    assertEquals(KeyState.FRESH, presenceOf(file = false) { null })
  }

  @Test
  fun aKeystoreThatFailsIsNotAKeyThatIsGone() {
    for (failure in listOf(UnrecoverableKeyException("busy"), ProviderException("busy"))) {
      assertEquals(KeyState.EXISTING, presenceOf(file = true) { throw failure })
      assertEquals("no file, so no database key either way", KeyState.LOST, presenceOf(file = false) { throw failure })
    }
  }

  @Test
  fun anErrorSaysNothingOfTheKey() {
    assertThrows(OutOfMemoryError::class.java) { presenceOf(file = true) { throw OutOfMemoryError() } }
  }

  /** Each look takes the next of [looks]. */
  private fun stagingKey(vararg looks: () -> SecretKey?, itemsWait: Boolean = true): SecretKey {
    val next = looks.iterator()
    return findOrMakeStagingKey(
      read = {
        steps += "look"
        next.next()()
      },
      itemsWait = { itemsWait },
      pause = { steps += "pause" },
    ) { itemsLost ->
      steps += "make, items lost: $itemsLost"
      made
    }
  }

  @Test
  fun aStagingKeyThatIsThereIsKept() {
    assertSame(key, stagingKey({ key }))
    assertEquals(listOf("look"), steps)
  }

  @Test
  fun aStagingKeyThatTheSecondLookFindsIsKept() {
    assertSame(key, stagingKey({ null }, { key }))
    assertEquals(listOf("look", "pause", "look"), steps)
  }

  @Test
  fun aStagingKeyThatTwoLooksDoNotFindIsMade() {
    assertSame(made, stagingKey({ null }, { null }))
    assertEquals(listOf("look", "pause", "look", "make, items lost: true"), steps)
  }

  @Test
  fun withNothingWaitingTheFirstLookDecides() {
    assertSame(made, stagingKey({ null }, itemsWait = false))
    assertEquals(listOf("look", "make, items lost: false"), steps)
  }

  @Test
  fun aLookThatFailsMakesNoStagingKey() {
    val busy = UnrecoverableKeyException("busy")
    assertSame(busy, assertThrows(UnrecoverableKeyException::class.java) { stagingKey({ throw busy }) })
    assertSame(busy, assertThrows(UnrecoverableKeyException::class.java) { stagingKey({ null }, { throw busy }) })
    assertEquals(listOf("look", "look", "pause", "look"), steps)
  }
}

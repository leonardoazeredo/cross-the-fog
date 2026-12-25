package codes.madera.crossfog.platform

import expo.modules.kotlin.exception.CodedException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** Who gets the answer of the system's save dialog, and what keeps the next one from starting. */
class SaveAsRequestTest {
  private val request = SaveAsRequest()

  private class Caller : (Result<String?>) -> Unit {
    val got = mutableListOf<Result<String?>>()
    override fun invoke(result: Result<String?>) {
      got += result
    }
  }

  private fun answer(document: String? = "content://made-up/1", ok: Boolean = true, code: Int = SAVE_AS_REQUEST) =
    request.answer(code, ok, document)

  private fun waitingCaller() = Caller().also { request.start(it) {} }

  private fun documents(caller: Caller) = caller.got.map { it.getOrThrow() }

  @Test
  fun theAnswerReachesTheCaller() {
    val caller = waitingCaller()
    assertTrue(caller.got.isEmpty())
    answer()
    assertEquals(listOf("content://made-up/1"), documents(caller))
  }

  @Test
  fun cancelGivesNullAlsoWithADocument() {
    val caller = waitingCaller()
    answer(ok = false)
    assertEquals(listOf(null), documents(caller))
  }

  @Test
  fun okWithoutADocumentGivesNull() {
    val caller = waitingCaller()
    answer(document = null)
    assertEquals(listOf(null), documents(caller))
  }

  @Test
  fun anAnswerNobodyWaitsForDoesNothing() {
    answer()
    val caller = waitingCaller()
    assertTrue(caller.got.isEmpty())
  }

  @Test
  fun anAnswerWithAnotherCodeIsNotOurs() {
    val caller = waitingCaller()
    answer(code = SAVE_AS_REQUEST + 1)
    assertTrue(caller.got.isEmpty())
    answer()
    assertEquals(listOf("content://made-up/1"), documents(caller))
  }

  @Test
  fun aSecondAnswerDoesNothing() {
    val caller = waitingCaller()
    answer()
    answer(document = "content://made-up/2")
    assertEquals(listOf("content://made-up/1"), documents(caller))
  }

  @Test
  fun aStartThatThrowsTellsItsCallerAndTheNextOneWorks() {
    val failure = IllegalStateException("no dialog")
    val first = Caller()
    request.start(first) { throw failure }
    assertSame(failure, first.got.single().exceptionOrNull())

    val second = waitingCaller()
    answer()
    assertEquals(1, first.got.size)
    assertEquals(listOf("content://made-up/1"), documents(second))
  }

  @Test
  fun anErrorFromTheStartIsAnsweredAndFreesTheSlotToo() {
    val failure = Error("no dialog")
    val first = Caller()
    request.start(first) { throw failure }
    assertSame(failure, first.got.single().exceptionOrNull())

    val second = waitingCaller()
    answer()
    assertEquals(1, first.got.size)
    assertEquals(listOf("content://made-up/1"), documents(second))
  }

  @Test
  fun aSecondStartIsRefusedAtOnceAndTheFirstStillGetsItsAnswer() {
    val first = waitingCaller()
    val second = Caller()
    var launched = false
    request.start(second) { launched = true }

    assertEquals("ERR_SAVE_AS_BUSY", (second.got.single().exceptionOrNull() as CodedException).code)
    assertEquals(false, launched)
    assertTrue(first.got.isEmpty())
    answer()
    assertEquals(listOf("content://made-up/1"), documents(first))
    assertEquals(1, second.got.size)
  }

  @Test
  fun anAnswerThatComesWhileTheStartRunsIsTaken() {
    val caller = Caller()
    request.start(caller) { answer() }
    assertEquals(listOf("content://made-up/1"), documents(caller))
  }

  @Test
  fun aStartThatThrowsAfterItsAnswerSettlesNothingMore() {
    val first = Caller()
    val second = Caller()
    request.start(first) {
      answer()
      request.start(second) {}
      throw IllegalStateException("late")
    }
    assertEquals(listOf("content://made-up/1"), documents(first))
    assertTrue(second.got.isEmpty())
    answer(document = "content://made-up/2")
    assertEquals(listOf("content://made-up/2"), documents(second))
  }

  // 1 is the web view's file chooser; 4137, 5394 and 8524 are expo-document-picker's, expo-file-system's and
  // expo-sharing's; 0x4c4e is Expo's local network permission. A new library's own activity result code belongs here.
  @Test
  fun theRequestCodeIsNoneThatAnInstalledLibraryUses() {
    assertTrue(SAVE_AS_REQUEST in 2..0xFFFF)
    assertTrue(SAVE_AS_REQUEST !in listOf(4137, 5394, 8524, 0x4c4e))
  }
}

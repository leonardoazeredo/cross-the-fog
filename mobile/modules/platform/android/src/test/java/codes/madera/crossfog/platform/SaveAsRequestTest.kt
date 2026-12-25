package codes.madera.crossfog.platform

import expo.modules.kotlin.exception.CodedException
import expo.modules.kotlin.exception.Exceptions
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** Who gets the answer of the system's save dialog, and what keeps the next one from starting. */
class SaveAsRequestTest {
  private val request = SaveAsRequest()

  // The codes of the dialogs that were opened, oldest first.
  private val codes = mutableListOf<Int>()

  private class Caller : (Result<String?>) -> Unit {
    val got = mutableListOf<Result<String?>>()
    override fun invoke(result: Result<String?>) {
      got += result
    }
  }

  private fun start(
    caller: Caller,
    screenEnds: () -> Boolean = { false },
    on: SaveAsRequest = request,
    launch: () -> Unit = {},
  ) = on.start(caller, screenEnds) {
    codes += it
    launch()
  }

  private fun answer(document: String? = "content://made-up/1", ok: Boolean = true, code: Int = codes.last()) =
    request.answer(code, ok, document)

  private fun waitingCaller() = Caller().also { start(it) }

  private fun documents(caller: Caller) = caller.got.map { it.getOrThrow() }

  private fun codeOf(caller: Caller) = (caller.got.single().exceptionOrNull() as CodedException).code

  private fun assertTheNextOneWorks() {
    val next = waitingCaller()
    answer()
    assertEquals(listOf("content://made-up/1"), documents(next))
  }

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
    answer(code = SAVE_AS_REQUESTS.first)
    val caller = Caller()
    start(caller)
    assertTrue(caller.got.isEmpty())
  }

  @Test
  fun anAnswerWithAnotherCodeIsNotOurs() {
    val caller = waitingCaller()
    answer(code = codes.last() + 1)
    assertTrue(caller.got.isEmpty())
    answer()
    assertEquals(listOf("content://made-up/1"), documents(caller))
  }

  @Test
  fun aLateAnswerToAnEarlierDialogDoesNotLandInTheNextOne() {
    val first = waitingCaller()
    request.activityDestroyed(finishing = true)
    val second = waitingCaller()
    assertNotEquals(codes[0], codes[1])
    answer(document = "content://made-up/late", code = codes[0])
    assertTrue(second.got.isEmpty())
    answer()
    assertEquals(1, first.got.size)
    assertEquals(listOf("content://made-up/1"), documents(second))
  }

  @Test
  fun aNewModuleDoesNotStartWithTheCodeOfTheOldOne() {
    start(Caller())
    start(Caller(), on = SaveAsRequest())
    assertNotEquals(codes[0], codes[1])
  }

  @Test
  fun theCodesStayInTheirRangeAndComeRoundAfterAllOfThem() {
    repeat(SAVE_AS_REQUESTS.count() + 1) {
      waitingCaller()
      answer()
    }
    assertTrue(codes.all { it in SAVE_AS_REQUESTS })
    assertEquals(SAVE_AS_REQUESTS.count(), codes.toSet().size)
    assertEquals(codes.first(), codes.last())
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
    start(first) { throw failure }
    assertSame(failure, first.got.single().exceptionOrNull())
    assertTheNextOneWorks()
    assertEquals(1, first.got.size)
  }

  @Test
  fun anErrorFromTheStartIsAnsweredAndFreesTheSlotToo() {
    val failure = Error("no dialog")
    val first = Caller()
    start(first) { throw failure }
    assertSame(failure, first.got.single().exceptionOrNull())
    assertTheNextOneWorks()
    assertEquals(1, first.got.size)
  }

  @Test
  fun aScreenThatIsEndingOpensNoDialogAndTheNextSaveWorks() {
    val first = Caller()
    start(first, screenEnds = { true })
    assertTrue(codes.isEmpty())
    assertEquals(Exceptions.MissingActivity().code, codeOf(first))
    assertTheNextOneWorks()
    assertEquals(1, first.got.size)
  }

  @Test
  fun noScreenAtAllIsAnsweredAndTheNextSaveWorks() {
    val failure = Exceptions.MissingActivity()
    val first = Caller()
    start(first, screenEnds = { throw failure })
    assertSame(failure, first.got.single().exceptionOrNull())
    assertTheNextOneWorks()
  }

  @Test
  fun aSecondStartIsRefusedAtOnceAndTheFirstStillGetsItsAnswer() {
    val first = waitingCaller()
    val second = Caller()
    start(second)

    assertEquals("ERR_SAVE_AS_BUSY", codeOf(second))
    assertEquals(1, codes.size)
    assertTrue(first.got.isEmpty())
    answer()
    assertEquals(listOf("content://made-up/1"), documents(first))
    assertEquals(1, second.got.size)
  }

  @Test
  fun anAnswerThatComesWhileTheStartRunsIsTaken() {
    val caller = Caller()
    start(caller) { answer() }
    assertEquals(listOf("content://made-up/1"), documents(caller))
  }

  @Test
  fun aStartThatThrowsAfterItsAnswerSettlesNothingMore() {
    val first = Caller()
    val second = Caller()
    start(first) {
      answer()
      start(second)
      throw IllegalStateException("late")
    }
    assertEquals(listOf("content://made-up/1"), documents(first))
    assertTrue(second.got.isEmpty())
    answer(document = "content://made-up/2")
    assertEquals(listOf("content://made-up/2"), documents(second))
  }

  @Test
  fun aFinishedActivityEndsTheWaitWithAnErrorAndFreesTheSlot() {
    val first = waitingCaller()
    request.activityDestroyed(finishing = true)
    assertEquals("ERR_SAVE_AS_LOST", codeOf(first))
    assertTheNextOneWorks()
    assertEquals(1, first.got.size)
  }

  @Test
  fun anActivityThatIsMadeAgainKeepsTheWait() {
    val caller = waitingCaller()
    request.activityDestroyed(finishing = false)
    assertTrue(caller.got.isEmpty())
    answer()
    assertEquals(listOf("content://made-up/1"), documents(caller))
  }

  // 1 is the web view's file chooser; 4137, 5394 and 8524 are expo-document-picker's, expo-file-system's and
  // expo-sharing's; 0x4c4e is Expo's local network permission. A new library's own activity result code belongs here.
  @Test
  fun theRequestCodesAreNoneThatAnInstalledLibraryUses() {
    assertTrue(SAVE_AS_REQUESTS.first > 1 && SAVE_AS_REQUESTS.last <= 0xFFFF)
    assertTrue(listOf(4137, 5394, 8524, 0x4c4e).none { it in SAVE_AS_REQUESTS })
  }
}

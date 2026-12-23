package codes.madera.crossfog.watch.presentation.features.recording

import codes.madera.crossfog.watch.R
import org.junit.Assert.assertEquals
import org.junit.Test

class RecordingSavedMessageTest {
    @Test
    fun aWalkInTheOutboxIsSaidToBeSaved() {
        assertEquals(R.string.recording_rec_saved, recordingSavedMessage(queued = true))
    }

    @Test
    fun aWalkThatIsNotInItIsSaidToBeNotReadyForThePhone() {
        assertEquals(R.string.recording_rec_saved_not_queued, recordingSavedMessage(queued = false))
    }
}

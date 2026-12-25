package codes.madera.crossfog.watch.link

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * What the pairing and the recorder's hook have to tell the hand-off. `AppContainer` builds both through here and not by
 * itself, so that a test can hold the three. [handOff] is asked for only once there is something to tell.
 */
internal class HandOffJoin(
    private val scope: CoroutineScope,
    private val handOff: () -> WatchHandOff,
) {
    /** The old phone is forgotten before the pairing says that it worked, and the look for the new one follows that. */
    fun pairing(build: (phoneReplaced: () -> Unit) -> WatchPairing): WatchPairing {
        val pairing = build { handOff().forgetPhone() }
        scope.launch {
            pairing.state.collect { if (it == PairingState.Paired) handOff().paired() }
        }
        return pairing
    }

    fun recordingHook(build: (onQueued: () -> Unit) -> RecordingOutboxHook): RecordingOutboxHook = build { handOff().walkSaved() }
}

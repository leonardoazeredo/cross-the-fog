package codes.madera.crossfog.platform

import codes.madera.crossfog.link.PinStore

internal data class LinkStatus(val paired: Boolean, val reachable: Boolean)

/** What [LinkState.look] found. */
internal sealed interface PairedLook {
  /** With the pin, so that a caller can tell one watch from the next. */
  class Paired(val pin: ByteArray) : PairedLook

  data object NotPaired : PairedLook

  /** The pin or the key could not be looked up, which is no proof of either. */
  class CannotTell(val why: Exception) : PairedLook
}

/**
 * What the page can ask of the link today, and the listener with [look]. Nothing looks for the watch yet, so [status]
 * reports nothing reachable. "Paired" is a pin together with the Keystore key it was paired for. [clearPin] is what
 * [unpair] clears the pin with: the pairing's, which also ends a pairing that runs.
 */
internal class LinkState(
  private val pins: PinStore,
  private val identityPresent: () -> Boolean = { true },
  private val onChange: (LinkStatus) -> Unit = {},
  private val clearPin: () -> Unit = pins::clear,
  private val onUnpair: () -> Unit = {},
) {
  fun status(): LinkStatus {
    val (status, cleared) = read()
    return if (cleared) announce() else status
  }

  /**
   * Whether the phone is paired, for a caller to whom a failure must not read as "not paired", as it does in [status].
   * Unlike that, it leaves a pin whose key is gone where it is. It may block in the Keystore.
   */
  fun look(): PairedLook = try {
    val pin = pins.get()
    if (pin != null && identityPresent()) PairedLook.Paired(pin) else PairedLook.NotPaired
  } catch (e: Exception) {
    PairedLook.CannotTell(e)
  }

  /**
   * Tells the page the status as it is stored now, and returns what it said last. It looks again after each event,
   * because a pairing or an unpair on another thread can change the status and announce it in between, and the last
   * event must be the true one. Never call it with a lock held.
   */
  fun announce(): LinkStatus {
    var said = read().first
    while (true) {
      onChange(said)
      val now = read().first
      if (now == said) return said
      said = now
    }
  }

  /** The status, and whether reading it cleared a stale pin, which the caller must announce. */
  private fun read(): Pair<LinkStatus, Boolean> {
    var cleared = false
    val paired = try {
      when {
        pins.get() == null -> false
        identityPresent() -> true
        else -> {
          // The watch trusts this phone's key, and with that key gone (a lost Keystore entry) no session can
          // be made, so the pin is a pairing in name only: clear it. Asked again there, because a pairing may
          // have made its key and stored its pin since the first answer.
          cleared = pins.clearIfStale { !identityPresent() }
          !cleared && pins.get() != null
        }
      }
    } catch (e: Exception) {
      // A pin store that cannot be read is no proof of a pairing, a Keystore that cannot answer says nothing
      // about the key, and a clear that failed may have left the pin. The next status asks again.
      false
    }
    return LinkStatus(paired, reachable = false) to cleared
  }

  /**
   * Clears the pin, and throws what the clear throws. Also then [onUnpair] is called and the status announced: the
   * sessions with the watch must end whatever became of the pin, and a clear that throws may have removed it. Neither
   * comes before the clear, or who hears of it could still find the old pin.
   */
  fun unpair() {
    try {
      clearPin()
    } finally {
      onUnpair()
      announce()
    }
  }
}

package codes.madera.crossfog.platform

import codes.madera.crossfog.link.PinStore

internal data class LinkStatus(val paired: Boolean, val reachable: Boolean)

/** What [LinkState.look] found. */
internal sealed interface PairedLook {
  /** With the pin, so that a caller can tell one watch from the next. */
  class Paired(val pin: ByteArray) : PairedLook

  data object NotPaired : PairedLook

  /** The pin or the key could not be looked up, which is no proof of either. With the pin if that much was read. */
  class CannotTell(val why: Throwable, val pin: ByteArray?) : PairedLook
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
  private val onPairing: () -> Unit = {},
) {
  /** Not paired also when that could not be read. */
  fun status(): LinkStatus {
    val (status, cleared) = read()
    val said = if (cleared) announce() else null
    return said ?: status ?: LinkStatus(paired = false, reachable = false)
  }

  /**
   * Whether the phone is paired, for a caller to whom a failure must not read as "not paired", as it does in [status].
   * Unlike that, it leaves a pin whose key is gone where it is. It may block in the Keystore.
   */
  fun look(): PairedLook {
    var pin: ByteArray? = null
    return try {
      pin = pins.get()
      if (pin != null && identityPresent()) PairedLook.Paired(pin) else PairedLook.NotPaired
    } catch (t: Throwable) {
      PairedLook.CannotTell(t, pin)
    }
  }

  /**
   * Tells the page the status as it is stored now, and returns what it said last. It looks again after each event,
   * because a pairing or an unpair on another thread can change the status and announce it in between, and the last
   * event must be the true one. A status that cannot be read is not said, and the page keeps what it had: "not paired"
   * would be wrong with the pin still there. Null when nothing was said. Never call it with a lock held.
   *
   * [onPairing] comes first: what was stored has to reach who listens for the watch, also when the look here throws.
   */
  fun announce(): LinkStatus? {
    onPairing()
    var said: LinkStatus? = null
    while (true) {
      val now = read().first
      if (now == null || now == said) return said
      onChange(now)
      said = now
    }
  }

  /** The status, null when it cannot be read, and whether reading it cleared a stale pin, which the caller must announce. */
  private fun read(): Pair<LinkStatus?, Boolean> {
    var paired: Boolean? = null
    var cleared = false
    try {
      paired = when {
        pins.get() == null -> false
        identityPresent() -> true
        else -> {
          // The watch trusts this phone's key, and with that key gone (a lost Keystore entry) no session can
          // be made, so the pin is a pairing in name only: clear it. Asked again there, because a pairing may
          // have made its key and stored its pin since the first answer. Gone then too, the phone is not paired,
          // also when the clear fails.
          cleared = pins.clearIfStale { (!identityPresent()).also { if (it) paired = false } }
          !cleared && pins.get() != null
        }
      }
    } catch (e: Exception) {
      // A pin store that cannot be read is no proof of a pairing or of none, and a Keystore that cannot answer
      // says nothing about the key. The next status asks again.
    }
    return paired?.let { LinkStatus(it, reachable = false) } to cleared
  }

  /**
   * Clears the pin, and throws what the clear throws. Also then [onUnpair] is called and what is stored announced: the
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

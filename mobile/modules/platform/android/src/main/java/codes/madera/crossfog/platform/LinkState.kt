package codes.madera.crossfog.platform

import codes.madera.crossfog.link.PinStore

internal data class LinkStatus(val paired: Boolean, val reachable: Boolean)

/**
 * What the page can ask of the link today. Nothing looks for the watch yet, so [status] reports nothing reachable.
 * "Paired" is a pin together with the Keystore key it was paired for. [clearPin] is what [unpair] clears the pin with:
 * the pairing's, which also ends a pairing that runs.
 */
internal class LinkState(
  private val pins: PinStore,
  private val identityPresent: () -> Boolean = { true },
  private val onChange: (LinkStatus) -> Unit = {},
  private val clearPin: () -> Unit = pins::clear,
) {
  fun status(): LinkStatus {
    val (status, cleared) = read()
    return if (cleared) announce() else status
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

  fun unpair() {
    clearPin()
    announce()
  }
}

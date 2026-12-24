package codes.madera.crossfog.platform

import codes.madera.crossfog.link.PinStore
import codes.madera.crossfog.link.QrPayload

internal data class LinkStatus(val paired: Boolean, val reachable: Boolean)

internal enum class PairFailureKind(val code: String, val text: String) {
  /** The text is not a pairing code this version reads. */
  INVALID_QR("ERR_INVALID_QR", "invalid pairing code"),

  /** No transport is registered, so nothing can reach a watch. */
  NO_TRANSPORT("ERR_NO_TRANSPORT", "no transport"),

  /** Another pairing is running. */
  BUSY("ERR_PAIR_BUSY", "a pairing is running"),

  /** No connection to the watch: refused, or none in time. */
  UNREACHABLE("ERR_PAIR_UNREACHABLE", "the watch cannot be reached"),

  /** The watch did not take the code: wrong, used or expired. */
  REFUSED("ERR_PAIR_REFUSED", "the watch refused the code"),

  /** What answered does not hold the key the code names. */
  WRONG_WATCH("ERR_PAIR_WRONG_WATCH", "not the watch of this code"),

  /** The watch was connected and did not answer in time. */
  TIMEOUT("ERR_PAIR_TIMEOUT", "the watch did not answer in time"),

  /** By the user or by an unpair. The watch may have stored this phone's key all the same. */
  CANCELLED("ERR_PAIR_CANCELLED", "the pairing was cancelled"),

  /** Anything else. The watch may have stored this phone's key all the same. */
  FAILED("ERR_PAIR_FAILED", "the pairing failed"),
}

/** The message is fixed text: the code it refuses holds a secret and is never repeated. */
internal class PairException(val kind: PairFailureKind) : Exception(kind.text)

internal fun pairCallFailure(e: Exception): Failure? =
  if (e is PairException) Failure(e.kind.code, e.kind.text) else null

/**
 * What the page can ask of the link today. [transport] carries a scanned code to the watch; none is
 * registered until a radio adapter exists, so [pair] refuses with [PairFailureKind.NO_TRANSPORT] and
 * [status] reports nothing reachable. "Paired" is a pin together with the Keystore key it was paired for.
 * [clearPin] is what [unpair] clears the pin with: the pairing's, which also ends a pairing that runs.
 */
internal class LinkState(
  private val pins: PinStore,
  private val identityPresent: () -> Boolean = { true },
  private val onChange: (LinkStatus) -> Unit = {},
  private val clearPin: () -> Unit = pins::clear,
  private val transport: ((QrPayload) -> Unit)? = null,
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

  fun pair(qr: String) {
    val payload = QrPayload.parse(qr) ?: throw PairException(PairFailureKind.INVALID_QR)
    val send = transport ?: throw PairException(PairFailureKind.NO_TRANSPORT)
    send(payload)
  }

  fun unpair() {
    clearPin()
    announce()
  }
}

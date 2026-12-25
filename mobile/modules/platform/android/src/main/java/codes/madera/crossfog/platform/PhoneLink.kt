package codes.madera.crossfog.platform

import codes.madera.crossfog.link.ItemKind
import codes.madera.crossfog.link.ItemLedger
import codes.madera.crossfog.link.PinStore
import java.io.File

/**
 * The phone's half of the link over its stores, built once per process: what the page asks of it
 * ([state]), the route queue and the activity sink a session uses ([routes], [sink]),
 * the session's close and refusal handler ([events]), pairing ([pairing]), and the pin store ([pins]). Sessions must use
 * that one: [state] clears a pin whose key is gone under its monitor, which another instance would not share.
 * [identity] is asked whether it is there under that monitor, so it must not touch the pairing, whose lock is taken first.
 * [emit] carries a named event to the page; an event holds only ids, a revision or the two link-status flags,
 * never a scanned code, a key or a pin. `routeSetAside` says a route will not be offered to the watch until the
 * page queues it again: it was moved aside, or could not be and stays in the outbox.
 *
 * Who listens for the watch hears two things apart, each on the thread that caused it: [onPairing], the pairing may have
 * changed, once a pairing's store of its pin or the clear of a stale one has worked or failed, before each announcement of
 * the status and whatever becomes of that, and again after a look at the status that failed; and [onUnpair], an unpair was
 * asked for, once the clear has worked or failed. Both must return at once and not throw, and [onPairing] must wait for
 * nothing: the pairing's lock is held after the store.
 */
internal class PhoneLink(
  staging: StagingStore,
  outbox: StagingStore,
  linkDir: File,
  syncDir: (File) -> Unit,
  identity: LinkIdentity,
  log: (String) -> Unit,
  onPairing: () -> Unit,
  onUnpair: () -> Unit,
  emit: (name: String, payload: Map<String, Any?>) -> Unit,
) {
  private val ledger = ItemLedger(FileLedgerStore(linkDir, syncDir), ItemKind.ROUTE)

  val pins: PinStore = FilePinStore(linkDir, syncDir)

  // Who listens hears of the pin here, before the pairing's own connection is over. Also after a throw, which can come
  // with the new pin in its place.
  private val pairingPins = object : PinStore by pins {
    override fun put(pin: ByteArray) =
      try {
        pins.put(pin)
      } finally {
        onPairing()
      }
  }

  val pairing = PhonePairing(pairingPins, identity, ::announceStatus, log)

  val state = LinkState(
    pins,
    identity.isPresent,
    onChange = { status -> emit("linkStatus", mapOf("paired" to status.paired, "reachable" to status.reachable)) },
    clearPin = pairing::unpair,
    onUnpair = onUnpair,
    onPairing = onPairing,
  )

  val routes = OutboxRoutes(outbox, ledger, SetAsideCounts(linkDir, syncDir), log) { id, revision ->
    emit("routeSaved", mapOf("routeId" to id, "revision" to revision))
  }

  val sink = StagingSink(staging) { id -> emit("activityStaged", mapOf("activityId" to id)) }

  val events = LedgerEvents(ledger, routes) { id, revision ->
    emit("routeSetAside", buildMap { put("routeId", id); if (revision != null) put("revision", revision) })
  }

  // The pairing and the state need each other, so one of them goes through a function.
  private fun announceStatus() {
    state.announce()
  }
}

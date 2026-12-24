package codes.madera.crossfog.platform

import codes.madera.crossfog.link.Identity
import codes.madera.crossfog.link.ItemKind
import codes.madera.crossfog.link.ItemLedger
import codes.madera.crossfog.link.PinStore
import java.io.File

/**
 * The phone's half of the link over its stores, built once per process: what the page asks of it
 * ([state]), the route queue and the activity sink a transport session will use ([routes], [sink]),
 * the session's close and refusal handler ([events]), pairing ([pairing]), and the pin store ([pins]). Sessions must use
 * that one: [state] clears a pin whose key is gone under its monitor, which another instance would not share.
 * [identityPresent] is asked under that monitor, so it must not touch the pairing, whose lock is taken first.
 * [emit] carries a named event to the page; an event holds only ids, a revision or the two link-status flags,
 * never a scanned code, a key or a pin. `routeSetAside` says a route will not be offered to the watch until the
 * page queues it again: it was moved aside, or could not be and stays in the outbox.
 */
internal class PhoneLink(
  staging: StagingStore,
  outbox: StagingStore,
  linkDir: File,
  syncDir: (File) -> Unit,
  identityPresent: () -> Boolean,
  identity: () -> Identity,
  log: (String) -> Unit,
  emit: (name: String, payload: Map<String, Any?>) -> Unit,
) {
  /** With this phone's identity in the Android Keystore, made when a pairing first needs it. */
  constructor(
    staging: StagingStore,
    outbox: StagingStore,
    linkDir: File,
    syncDir: (File) -> Unit,
    identityPresent: () -> Boolean,
    log: (String) -> Unit,
    emit: (name: String, payload: Map<String, Any?>) -> Unit,
  ) : this(staging, outbox, linkDir, syncDir, identityPresent, { KeystoreIdentity.loadOrCreate() }, log, emit)

  private val ledger = ItemLedger(FileLedgerStore(linkDir, syncDir), ItemKind.ROUTE)

  val pins: PinStore = FilePinStore(linkDir, syncDir)

  val pairing = PhonePairing(pins, identityPresent, identity, ::announceStatus, log)

  val state = LinkState(
    pins,
    identityPresent,
    onChange = { status -> emit("linkStatus", mapOf("paired" to status.paired, "reachable" to status.reachable)) },
    clearPin = pairing::unpair,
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

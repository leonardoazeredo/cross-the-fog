package codes.madera.crossfog.platform

import codes.madera.crossfog.link.ActivityOffer
import codes.madera.crossfog.link.ActivitySink
import codes.madera.crossfog.link.CloseInfo
import codes.madera.crossfog.link.CloseReason
import codes.madera.crossfog.link.ItemKind
import codes.madera.crossfog.link.ItemLedger
import codes.madera.crossfog.link.LedgerAction
import codes.madera.crossfog.link.LinkEvents
import codes.madera.crossfog.link.Messages
import codes.madera.crossfog.link.PhoneRouteStore
import codes.madera.crossfog.link.Refusal
import codes.madera.crossfog.link.RouteOffer
import codes.madera.crossfog.link.SaveResult

/**
 * The phone's routes for the watch, kept in the outbox [store]. Compound steps hold the store's own
 * monitor, so a route the page queues again between an offer and its confirmation is seen by the
 * compare in [markDelivered] and not lost. A route whose set-aside has failed [GIVEN_UP] times is given
 * up: it stays in the queue's folder and is not offered until a new copy of it is stored. [setAsides] is used
 * only under that monitor.
 */
internal class OutboxRoutes(
  private val store: StagingStore,
  private val ledger: ItemLedger,
  private val setAsides: SetAsideCounts,
  private val onDelivered: (routeId: String, revision: String) -> Unit,
) : PhoneRouteStore {
  /**
   * A route that will not be offered until the page queues it again, for the page to be told. [revision] is the
   * queued route's, or the refused one when the read failed; null when neither is known.
   */
  class Unoffered(val revision: String?)

  /** Refuses a route that does not parse, would not fit a frame once sent, or is filed under another id. */
  fun queue(id: String, bytes: ByteArray) {
    val offer = Frames.parseRouteOffer(bytes)
    if (offer.routeId != id) throw FrameException("route id does not match")
    synchronized(store) {
      // Cleared first: a stage that throws after its rename has still queued the new copy. Throws when it
      // cannot be written, or the old count would give the new copy up after a restart.
      val count = setAsides.clear(id)
      var stored = false
      try {
        store.stage(id, bytes) { stored = true }
      } finally {
        // The old copy is still the queued one, so it is as given up as it was.
        if (!stored) setAsides.set(id, count)
      }
    }
  }

  override fun nextQueued(): RouteOffer? {
    synchronized(store) {
      val queued = store.listOldestFirst()
      // An empty listing may be a failed one, and forgetting on it would offer given-up routes again. A count
      // left over in a queue that is really empty goes when its route is queued.
      if (queued.isNotEmpty()) setAsides.keepOnly(queued)
      val remaining = queued.filterTo(mutableListOf()) { setAsides.of(it) < GIVEN_UP }
      while (remaining.isNotEmpty()) {
        val id = ledger.prefer(remaining) ?: break
        remaining.remove(id)
        // An item that can never be opened must not hold up the routes behind it; the page removes
        // such files through discardUnreadableRoutes.
        val offer = try {
          store.read(id)?.let { Frames.parseRouteOffer(it) }
        } catch (e: UnreadableItemException) {
          null
        } catch (e: FrameException) {
          null
        }
        if (offer != null && offer.routeId == id) return offer
      }
      return null
    }
  }

  override fun markDelivered(routeId: String, revision: String): Boolean {
    synchronized(store) {
      // A route that cannot be opened now cannot be compared, so nothing is marked; the watch has it
      // already, and the queue offers whatever can still be read.
      val current = try {
        store.read(routeId)?.let { Frames.parseRouteOffer(it) }
      } catch (e: UnreadableItemException) {
        null
      } catch (e: FrameException) {
        null
      } ?: return false
      if (current.routeId != routeId || current.revision != revision) return false
      store.release(routeId)
      ledger.confirmed(routeId)
    }
    onDelivered(routeId, revision)
    return true
  }

  /**
   * Takes a route out of the queue without deleting it, and forgets its ledger counts. Returns the revision of
   * the route that left, or null when it is gone or cannot be opened, so the page can tell which send
   * this answers.
   */
  fun setAside(id: String): String? =
    synchronized(store) {
      val revision = try {
        store.read(id)?.let { Frames.parseRouteOffer(it) }?.takeIf { it.routeId == id }?.revision
      } catch (e: UnreadableItemException) {
        null
      } catch (e: FrameException) {
        null
      } catch (e: java.io.IOException) {
        null
      }
      store.setAside(id)
      ledger.forget(id)
      revision
    }

  /**
   * [setAside] for a route the watch refused, only if the queued copy still has the [offered] revision: a route
   * edited since is a different revision the watch has not seen, and stays queued. Null, with nothing counted,
   * when there is no queued copy, it cannot be opened or parsed, or it was edited meanwhile.
   *
   * A read or move that throws for any other reason, with the route still queued, is counted and rethrown, so
   * the endpoint closes the session instead of leaving the route queued behind a refusal. The [GIVEN_UP]th
   * failure gives the route up and does not throw, so the session goes on to the routes behind it. A failure
   * after the route left the queue is a set-aside that worked.
   */
  fun setAsideIfOffered(id: String, offered: String?): Unoffered? =
    synchronized(store) {
      var current: String? = null
      try {
        current = try {
          store.read(id)?.let { Frames.parseRouteOffer(it) }?.takeIf { it.routeId == id }?.revision
        } catch (e: UnreadableItemException) {
          null
        } catch (e: FrameException) {
          null
        }
        if (current == null || current != offered) return@synchronized null
        store.setAside(id)
      } catch (e: Exception) {
        // Asked of the file, since a read may be what failed, and what fails one can fail a listing too.
        if (store.holds(id)) {
          val failures = setAsides.of(id) + 1
          setAsides.set(id, failures)
          if (failures < GIVEN_UP) throw e
          return@synchronized Unoffered(current ?: offered)
        }
      }
      ledger.forget(id)
      setAsides.set(id, 0)
      Unoffered(current ?: offered)
    }

  private companion object {
    const val GIVEN_UP = 3
  }
}

/**
 * Where an activity the watch sent is kept until the page hands it off. It answers [SaveResult.ALREADY_HELD]
 * only for an activity still staged and readable: one the page already released is staged again, and the page's own
 * store, which ignores an id it holds, keeps it from becoming a second walk.
 */
internal class StagingSink(
  private val store: StagingStore,
  private val onStaged: (activityId: String) -> Unit,
) : ActivitySink {
  override fun store(offer: ActivityOffer): SaveResult {
    synchronized(store) {
      // Held only if it can be read: a copy sealed under a lost key, or damaged, would tell the watch
      // it can delete its own copy while the page can never use this one.
      val held = try {
        store.read(offer.activityId) != null
      } catch (e: UnreadableItemException) {
        false
      }
      if (held) return SaveResult.ALREADY_HELD
      store.stage(offer.activityId, Messages.encode(offer))
    }
    onStaged(offer.activityId)
    return SaveResult.SAVED
  }
}

/**
 * Applies what the ledger decides when a session ends: a route that failed locally every time is set
 * aside and announced, so the page can tell the user to send it again. A route the watch refused for
 * its content is set aside and announced at once, if the queued copy is still the revision that was
 * refused; one that cannot be set aside is announced when [OutboxRoutes] gives it up.
 * A demotion changes only the order [OutboxRoutes] offers its routes in, so nothing is done for one here.
 */
internal class LedgerEvents(
  private val ledger: ItemLedger,
  private val routes: OutboxRoutes,
  private val onRouteSetAside: (routeId: String, revision: String?) -> Unit,
) : LinkEvents {
  override fun ready() = Unit

  override fun closed(reason: CloseReason, itemId: String?) = Unit

  override fun itemRefused(refusal: Refusal) {
    for (action in ledger.onRefused(refusal.item)) {
      if (action is LedgerAction.SetAside && action.item.kind == ItemKind.ROUTE) {
        val unoffered = routes.setAsideIfOffered(action.item.id, refusal.revision) ?: continue
        onRouteSetAside(action.item.id, unoffered.revision)
      }
    }
  }

  override fun closedWith(info: CloseInfo) {
    for (action in ledger.onClosed(info)) {
      if (action is LedgerAction.SetAside && action.item.kind == ItemKind.ROUTE) {
        val revision = routes.setAside(action.item.id)
        onRouteSetAside(action.item.id, revision)
      }
    }
  }
}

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
import java.io.IOException

/**
 * The phone's routes for the watch, kept in the outbox [store]. Compound steps hold the store's own
 * monitor, so a route the page queues again between an offer and its confirmation is seen by the
 * compare in [markDelivered] and not lost. A route whose set-aside has failed [GIVEN_UP] times is given
 * up: it stays in the queue's folder and is not offered until a new copy of it is stored. [setAsides] and [ledger]
 * are used only under that monitor, since neither is thread-safe; what else uses the ledger does so in [locked].
 */
internal class OutboxRoutes(
  private val store: StagingStore,
  private val ledger: ItemLedger,
  private val setAsides: SetAsideCounts,
  private val log: (String) -> Unit,
  private val read: (String) -> ByteArray? = store::read,
  private val onDelivered: (routeId: String, revision: String) -> Unit,
) : PhoneRouteStore {
  /**
   * Confirmed routes whose queued copy is still to be deleted. In memory only: after a restart such a copy
   * is offered once more and the watch confirms it again.
   */
  private val undeleted = mutableSetOf<String>()

  /**
   * A route that will not be offered until the page queues it again, for the page to be told. [revision] is the
   * queued route's, or the refused one when the read failed; null when neither is known.
   */
  class Unoffered(val revision: String?)

  /** [block] under the store's monitor. */
  fun <T> locked(block: () -> T): T = synchronized(store, block)

  /** Refuses a route that does not parse, would not fit a frame once sent, or is filed under another id. */
  fun queue(id: String, bytes: ByteArray) {
    val offer = Frames.parseRouteOffer(bytes)
    if (offer.routeId != id) throw FrameException("route id does not match")
    synchronized(store) {
      // All cleared before the stage: one that throws after its rename has still queued the new copy, which a
      // pending delete must not remove and old counts must not give up. The count comes first because clearing
      // it throws when it cannot be written, and then nothing else may have been forgotten. The ledger's counts
      // are not put back when the stage fails: the old copy then starts again on its failures and demotion,
      // and what keeps a route from being offered does not rest on them.
      val count = setAsides.clear(id)
      val deletePending = undeleted.remove(id)
      ledger.forget(id)
      var stored = false
      try {
        store.stage(id, bytes) { stored = true }
      } finally {
        // The old copy is still the queued one, so it is as given up, and as much to be deleted, as it was.
        if (!stored) {
          setAsides.set(id, count)
          if (deletePending) undeleted += id
        }
      }
    }
  }

  override fun nextQueued(): RouteOffer? {
    synchronized(store) {
      retryDeletes()
      // A throw would close the session, and the watch's walks would not arrive either. Nothing is forgotten on a
      // failed listing, or given-up routes would be offered again.
      val queued = try {
        store.listOldestFirst()
      } catch (e: IOException) {
        log("queued routes not listed: ${e.javaClass.simpleName}")
        return null
      }
      setAsides.keepOnly(queued)
      val remaining = queued.filterTo(mutableListOf()) { it !in undeleted && setAsides.of(it) < GIVEN_UP }
      while (remaining.isNotEmpty()) {
        val id = ledger.prefer(remaining) ?: break
        remaining.remove(id)
        // A route that cannot be opened, or whose file cannot be read now, must not hold up the routes behind it; the
        // page removes through discardUnreadableRoutes those still unreadable when it loads. Any other exception is
        // the key's, which hits every route alike, so it goes up and closes the session.
        val offer = try {
          read(id)?.let { Frames.parseRouteOffer(it) }
        } catch (e: UnreadableItemException) {
          null
        } catch (e: IOException) {
          log("queued route not read: ${e.javaClass.simpleName}")
          null
        } catch (e: FrameException) {
          null
        } catch (e: OutOfMemoryError) {
          // Lack of memory can pass, so the route stays queued as it is; thrown, it would be first again every session.
          log("queued route not read: ${e.javaClass.simpleName}")
          null
        }
        if (offer != null && offer.routeId == id) return offer
      }
      return null
    }
  }

  private fun retryDeletes() {
    val pending = undeleted.iterator()
    while (pending.hasNext()) {
      try {
        store.release(pending.next())
        pending.remove()
      } catch (e: Exception) {
        logFailedDelete(e)
      }
    }
  }

  private fun logFailedDelete(e: Exception) = log("confirmed route not deleted: ${e.javaClass.simpleName}")

  private fun logFailedSetAside(e: Throwable) = log("route set-aside failed: ${e.javaClass.simpleName}")

  /** A route that cannot be looked up may still be queued, and must then not be taken for one that left. */
  private fun stillQueued(id: String): Boolean = try {
    store.holds(id)
  } catch (e: IOException) {
    true
  }

  /**
   * The watch has the route, so a copy that cannot be deleted still counts as delivered: it is reported,
   * left out of [nextQueued] and deleted later. A throw would offer it to the watch again, and after
   * repeated closes have the ledger set it aside and announce it as not sent. For the same reason a queued copy
   * that cannot be read does not throw: its class is logged and nothing is marked. An out-of-memory does go out:
   * a false for it would offer the route again at once, since its read may work then, for ever in one session.
   */
  override fun markDelivered(routeId: String, revision: String): Boolean {
    synchronized(store) {
      // A route that cannot be opened or read now cannot be compared, so nothing is marked; the watch has it
      // already, and the queue offers whatever can still be read. A throw for a failed read would end as one
      // for a failed delete would.
      val current = try {
        read(routeId)?.let { Frames.parseRouteOffer(it) }
      } catch (e: UnreadableItemException) {
        null
      } catch (e: IOException) {
        log("confirmed route not read: ${e.javaClass.simpleName}")
        null
      } catch (e: FrameException) {
        null
      } ?: return false
      if (current.routeId != routeId || current.revision != revision) return false
      try {
        store.release(routeId)
      } catch (e: Exception) {
        undeleted += routeId
        logFailedDelete(e)
      }
      ledger.confirmed(routeId)
    }
    onDelivered(routeId, revision)
    return true
  }

  /**
   * Takes a route the ledger gave up on out of the queue without deleting it, and forgets its ledger counts.
   * A move that fails does not throw: the route is given up at once, with no further tries, since it has
   * already failed as often as the ledger allows, and keeps its ledger counts until it is queued again. A
   * failure after the route left the queue is a set-aside that worked; a route that cannot be looked up counts
   * as still queued. The revision is null when the queued copy could not be read.
   */
  fun setAside(id: String): Unoffered =
    synchronized(store) {
      // Whatever keeps the copy from being read must not keep it in the queue.
      val revision = try {
        read(id)?.let { Frames.parseRouteOffer(it) }?.takeIf { it.routeId == id }?.revision
      } catch (e: Exception) {
        null
      } catch (e: OutOfMemoryError) {
        null
      }
      try {
        store.setAside(id)
      } catch (e: Exception) {
        logFailedSetAside(e)
        if (stillQueued(id)) {
          setAsides.set(id, GIVEN_UP)
          return@synchronized Unoffered(revision)
        }
      }
      ledger.forget(id)
      setAsides.set(id, 0)
      Unoffered(revision)
    }

  /**
   * [setAside] for a route the watch refused, only if the queued copy still has the [offered] revision: a route
   * edited since is a different revision the watch has not seen, and stays queued. Null, with nothing counted,
   * when there is no queued copy, it cannot be opened or parsed, or it was edited meanwhile.
   *
   * A read or move that throws any other exception, or runs out of memory, with the route still queued, is
   * counted and rethrown, so the session does not go on with the route queued behind a refusal; any other `Error`
   * is rethrown uncounted. The [GIVEN_UP]th failure gives the route up and does not throw, so the session goes on
   * to the routes behind it. A failure after the route left the queue is a set-aside that worked; a route that
   * cannot be looked up counts as still queued.
   */
  fun setAsideIfOffered(id: String, offered: String?): Unoffered? =
    synchronized(store) {
      var current: String? = null
      try {
        current = try {
          read(id)?.let { Frames.parseRouteOffer(it) }?.takeIf { it.routeId == id }?.revision
        } catch (e: UnreadableItemException) {
          null
        } catch (e: FrameException) {
          null
        }
        if (current == null || current != offered) return@synchronized null
        store.setAside(id)
      } catch (e: Throwable) {
        // By class: an out-of-memory counts like any failed set-aside, or the route, which the ledger has just
        // forgotten, would be first again in every session. Other errors are not this store's to count.
        if (e !is Exception && e !is OutOfMemoryError) throw e
        logFailedSetAside(e)
        // Asked of the file, since a read may be what failed, and what fails one can fail a listing too.
        if (stillQueued(id)) {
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
 * only for an activity still staged and readable, and only once [StagingStore.sync] has worked. One the page already
 * released is staged again, and the page's own store, which ignores an id it holds, keeps it from becoming a second
 * walk.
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
      if (held) {
        // The stage that wrote it may have failed at a sync, and the watch deletes its copy on this answer.
        store.sync()
        return SaveResult.ALREADY_HELD
      }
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

  override fun itemRefused(refusal: Refusal) =
    apply({ ledger.onRefused(refusal.item) }) { routes.setAsideIfOffered(it, refusal.revision) }

  override fun closedWith(info: CloseInfo) = apply({ ledger.onClosed(info) }, routes::setAside)

  /**
   * The ledger's decision and the set-aside are one hold of the store's monitor, so a route queued between
   * them is not taken for the one decided on. The page is told once the monitor is free.
   */
  private fun apply(decide: () -> List<LedgerAction>, setAside: (routeId: String) -> OutboxRoutes.Unoffered?) {
    val unoffered = routes.locked {
      decide()
        .filter { it is LedgerAction.SetAside && it.item.kind == ItemKind.ROUTE }
        .map { (it as LedgerAction.SetAside).item.id }
        .mapNotNull { id -> setAside(id)?.let { id to it.revision } }
    }
    for ((id, revision) in unoffered) onRouteSetAside(id, revision)
  }
}

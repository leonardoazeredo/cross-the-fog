package codes.madera.crossfog.platform

import android.util.Log

/** Carries a named event to a page. */
internal typealias LinkEmit = (name: String, payload: Map<String, Any?>) -> Unit

/**
 * One [PhoneLink] for the whole process, so a session uses the one the page queues through: its pending
 * deletes and counts are only right when there is one. It outlives any module, so modules [register] to
 * hear its events and the newest one does. Android types stay out, so it is tested on the JVM.
 */
internal class PhoneLinkHolder(private val log: (String) -> Unit) {
  // Volatile for ifMade(), which takes no lock.
  @Volatile private var link: PhoneLink? = null

  // Its own lock: a module registering or leaving must not wait while a link is being made.
  private val receivers = mutableListOf<LinkEmit>()

  /** The link, made by the [make] of the first call that succeeds. [make] must hold on to nothing of the module calling. */
  @Synchronized
  fun link(make: (LinkEmit) -> PhoneLink): PhoneLink = link ?: make(::emit).also { link = it }

  /** The link, or null while there is none; it never waits for one that is being made. */
  fun ifMade(): PhoneLink? = link

  fun register(receiver: LinkEmit) {
    synchronized(receivers) { receivers.add(receiver) }
  }

  fun unregister(receiver: LinkEmit) {
    synchronized(receivers) { receivers.remove(receiver) }
  }

  private fun emit(name: String, payload: Map<String, Any?>) {
    val receiver = synchronized(receivers) { receivers.lastOrNull() } ?: return
    try {
      receiver(name, payload)
    } catch (e: Throwable) {
      // A module being torn down can throw here, which would end a session after the item was stored.
      log("link event dropped: ${e.javaClass.simpleName}")
    }
  }
}

internal val processPhoneLink = PhoneLinkHolder { Log.w("Platform", it) }

package codes.madera.crossfog.watch.link

import codes.madera.crossfog.link.ownAddress
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Asks Android for the addresses of one found service, and returns at once with what ends the question. [answer] is
 * for any thread, with null when Android could not say. Only its first call counts.
 */
internal typealias LookUpService<S> = (service: S, answer: (addresses: List<InetAddress>?, port: Int) -> Unit) -> () -> Unit

/**
 * The bookkeeping of one run of discovery: the services Android has found, the one it is asked about, and the addresses
 * to hand out. [S] is Android's `NsdServiceInfo`, which no JVM test can make. Every method may be called from any
 * thread, and none throws: Android's own thread would take the app down with it.
 *
 * One look-up at a time: Android 13 and older refuse a second one beside it. They cannot end one either, so one that is
 * never answered stands in the way of the next runs too.
 */
internal class FoundServices<S : Any>(
    private val lookUp: LookUpService<S>,
    private val log: (String) -> Unit,
) {
    private class LookUp {
        // These are read and written under the lock.
        var answered = false
        var end: (() -> Unit)? = null
    }

    /** Visible so that a test can see who holds it. */
    internal val lock = ReentrantLock()
    private val changed = lock.newCondition()

    // These are read and written under the lock.
    private val waiting = ArrayDeque<S>()
    private var current: LookUp? = null
    private val given = mutableSetOf<InetSocketAddress>()
    private val ready = ArrayDeque<InetSocketAddress>()
    private var over = false

    /** Android names a service again when it hears of it again. */
    fun found(service: S) {
        lock.withLock { waiting.addLast(service) }
        lookUpNext()
    }

    /** An address that was not given before, or null when none came within [limitMs] or before a [cancel]. */
    fun next(limitMs: Long): InetSocketAddress? =
        lock.withLock {
            var left = TimeUnit.MILLISECONDS.toNanos(limitMs)
            while (!over && ready.isEmpty() && left > 0) left = changed.awaitNanos(left)
            if (over) null else ready.removeFirstOrNull()
        }

    /** Ends the wait, or one that begins later. Nothing is looked up from here on, but [stop] gives back what is. */
    fun cancel() =
        lock.withLock {
            over = true
            changed.signalAll()
        }

    fun stop() {
        val end =
            lock.withLock {
                cancel()
                current?.end.also { current = null }
            }
        if (end != null) guarded(end)
    }

    private fun lookUpNext() {
        while (true) {
            val service: S
            val next = LookUp()
            lock.withLock {
                if (over || current != null) return
                service = waiting.removeFirstOrNull() ?: return
                current = next
            }
            begin(next, service)
        }
    }

    private fun begin(
        next: LookUp,
        service: S,
    ) {
        val end =
            try {
                lookUp(service) { addresses, port -> answered(next, addresses, port) }
            } catch (t: Throwable) {
                note(t)
                lock.withLock { if (current === next) current = null }
                return
            }
        // A stop that came meanwhile found nothing to end.
        val isNobodys =
            lock.withLock {
                next.end = end
                !next.answered && current !== next
            }
        if (isNobodys) guarded(end)
    }

    private fun answered(
        to: LookUp,
        addresses: List<InetAddress>?,
        port: Int,
    ) {
        lock.withLock {
            to.answered = true
            if (current !== to) return
            current = null
            val address = ownAddress(addresses.orEmpty())?.takeIf { port in 1..0xFFFF }?.let { InetSocketAddress(it, port) }
            if (address != null && given.add(address)) {
                ready.addLast(address)
                changed.signalAll()
            }
        }
        if (addresses == null) say { "hand-off: look-up failed" }
        lookUpNext()
    }

    private inline fun guarded(call: () -> Unit) {
        try {
            call()
        } catch (t: Throwable) {
            note(t)
        }
    }

    private fun note(t: Throwable) = say { "hand-off: ${t.javaClass.simpleName}" }

    private inline fun say(line: () -> String) {
        try {
            log(line())
        } catch (e: Throwable) {
            // the look-ups matter more than the line
        }
    }
}

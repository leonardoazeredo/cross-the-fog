@file:Suppress("TooGenericExceptionCaught", "SwallowedException")

package codes.madera.crossfog.watch.link

import codes.madera.crossfog.link.ActivityOffer
import codes.madera.crossfog.link.ActivityOutbox
import codes.madera.crossfog.link.ByteStream
import codes.madera.crossfog.link.Clock
import codes.madera.crossfog.link.CloseInfo
import codes.madera.crossfog.link.Identity
import codes.madera.crossfog.link.LinkConfig
import codes.madera.crossfog.link.LinkEvents
import codes.madera.crossfog.link.PinStore
import codes.madera.crossfog.link.RouteOffer
import codes.madera.crossfog.link.SaveResult
import codes.madera.crossfog.link.SecureSession
import codes.madera.crossfog.link.SessionDriver
import codes.madera.crossfog.link.Sessions
import codes.madera.crossfog.link.WatchRouteStore
import codes.madera.crossfog.link.WifiLimits
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

internal typealias NewWatchSession =
    (ByteStream, Identity, PinStore, WatchRouteStore, ActivityOutbox, Clock, LinkConfig, LinkEvents) -> SecureSession

/**
 * Decides when the watch turns Wi-Fi on to meet the phone, finds the phone and runs one normal session with it, in
 * which walks go out and routes come in.
 *
 * One attempt at a time, in blocking steps on a daemon thread of its own: is the watch paired, its key, the wake lock,
 * Wi-Fi, the last address that worked, then discovery. A connection counts once it is `ready`; whatever ends one before
 * that means the next address, since a wrong host, a refusal and a lost connection cannot be told apart for sure. The
 * session ends by itself after [LinkConfig.silenceTimeoutMs] with nothing to carry, as the protocol has no message for
 * that. Discovery and the multicast lock are given back as soon as a session is ready. Every way out gives back what is
 * still held, in reverse, and Wi-Fi and the wake lock only once the connection's driver has ended: its last bytes may
 * still be on their way before that.
 *
 * [walkSaved], [appOpened], [stop] and [forgetPhone] may be called from any thread. They wait for nothing and never
 * throw: a trigger only leaves a note, and the attempt's thread looks at the pairing, the recording and the queue, any
 * of which can block. The parts are called on that thread, but for what [HandOffParts.kt][WifiRequest] says of
 * `cancel`. The link's stores and events are called on the session's thread; the queue is also read on the attempt's,
 * between two attempts.
 *
 * Lock order: [lock] comes last. It is held to look at the fields and to decide, never across a call into a part, a
 * socket, a driver, a store, an event or [log], since each of them can block or come back here. The wait for a driver's
 * end is on a condition of it.
 *
 * @param link the process's one [WatchLink].
 * @param loadIdentity this watch's key. It must never make one: a new key would make a stale pin look good for ever.
 * @param requestWifi asks for Wi-Fi and returns at once; a throw has taken nothing. What it is given is to be called,
 *   on any thread, when the network that [WifiRequest.await] gave is lost or this watch's address on it is another,
 *   and for nothing else.
 * @param recording whether a walk is being recorded now.
 * @param clock must go on while the watch sleeps.
 * @param log gets a role and the class of what was thrown, or a fixed line of the driver's, nothing else: a connect
 *   error's text holds the phone's address. Called on any thread.
 */
@Suppress("LongParameterList", "TooManyFunctions")
internal class WatchHandOff(
    private val link: WatchLink,
    private val loadIdentity: () -> Identity,
    private val requestWifi: (onLost: () -> Unit) -> WifiRequest,
    private val wakeLock: HeldLock,
    private val multicastLock: HeldLock,
    private val addresses: AddressStore,
    private val recording: () -> Boolean,
    private val clock: Clock,
    private val log: (String) -> Unit,
    private val config: LinkConfig = WifiLimits.WATCH,
    private val newSession: NewWatchSession = Sessions::normalWatch,
    private val startDriver: (SessionDriver) -> Unit = SessionDriver::start,
    private val startThread: (() -> Unit) -> Unit = { Thread(it, "link-hand-off").apply { isDaemon = true }.start() },
) {
    /** In the order of their weight: of two notes the later one stays. */
    private enum class Trigger { APP_OPENED, WALK_SAVED }

    private class Ended(
        val at: Long,
        val reachedReady: Boolean,
    )

    /** Goes no further than [Attempt.run]: the attempt was stopped, or its network lost, between two steps. */
    private class EndedException : Exception()

    /** Visible so that a test can see who holds it. */
    internal val lock = ReentrantLock()
    private val changed = lock.newCondition()

    // These four are read and written under the lock.
    private var noted: Trigger? = null
    private var forgetAsked = false
    private var running = false
    private var attempt: Attempt? = null

    // Only the attempt's thread uses it, and one is over before the next one starts.
    private var last: Ended? = null

    /** A walk was queued: tries whatever the last attempt came to. */
    fun walkSaved() = trigger(Trigger.WALK_SAVED)

    /**
     * The app came to the front. It tries unless a recording runs or the last attempt is too fresh: away from home each
     * one costs [NETWORK_MS] of Wi-Fi search, while at home a route sent just now should not have to wait.
     */
    fun appOpened() = trigger(Trigger.APP_OPENED)

    /**
     * Ends the attempt, if any, and forgets the trigger it remembered, so none follows by itself. It does not wait for
     * the end: a ready session still gets its last messages out.
     */
    fun stop() {
        val stopped = lock.withLock { markStopped() }
        stopped?.end()
    }

    /**
     * Another phone was paired: does what [stop] does, and drops what the old phone left, its address and the wait of
     * [appOpened] after its last attempt. Both go on the attempt's thread, once the attempt is over, since that may be
     * storing them now; no other begins before.
     */
    fun forgetPhone() {
        var idle = false
        val stopped =
            lock.withLock {
                forgetAsked = true
                idle = takeThread()
                markStopped()
            }
        stopped?.end()
        if (idle) startRun()
    }

    /** Under the lock. */
    private fun markStopped(): Attempt? {
        noted = null
        return attempt?.also { it.stopped = true }
    }

    private fun trigger(kind: Trigger) {
        var idle = false
        val connection =
            lock.withLock {
                noted = maxOf(noted ?: kind, kind)
                idle = takeThread()
                attempt?.connection
            }
        // The session may be running and find the walk now. The note stays all the same, as this one may be closing.
        connection?.driver?.wake()
        if (idle) startRun()
    }

    /** Whether the caller must start the thread. Under the lock. */
    private fun takeThread(): Boolean = !running.also { running = true }

    private fun startRun() {
        try {
            startThread(::run)
        } catch (t: Throwable) {
            // The note stays for the next trigger.
            lock.withLock { running = false }
            note(t)
        }
    }

    // Nothing may get out of this thread: on Android that ends the process, which may be recording a walk.
    private fun run() {
        try {
            var previous: Attempt? = null
            while (true) {
                val next = Attempt()
                var kind: Trigger? = null
                // One step with the note, or an attempt could begin between the two and dial the old phone.
                val forget = lock.withLock { takeForget().also { if (!it) kind = takeNote(next) } }
                // Each by itself: a note left meanwhile must still be looked at.
                if (forget) {
                    // Here and not in forgetPhone: an attempt sets it as it ends, on this thread, so none of the old
                    // phone's can set it again after this.
                    last = null
                    guarded(addresses::clear)
                } else {
                    val trigger = kind ?: return
                    guarded { if (isDue(trigger, previous)) next.run() }
                    previous = next
                }
            }
        } catch (t: Throwable) {
            lock.withLock {
                running = false
                attempt = null
            }
            note(t)
        }
    }

    /** Under the lock. */
    private fun takeForget(): Boolean = forgetAsked.also { forgetAsked = false }

    /**
     * One step, so that a trigger finds either a thread that will see its note or none, and a stop finds the attempt.
     * Under the lock.
     */
    private fun takeNote(next: Attempt): Trigger? =
        noted.also {
            noted = null
            running = it != null
            attempt = if (running) next else null
        }

    private fun isDue(
        kind: Trigger,
        previous: Attempt?,
    ): Boolean =
        when {
            kind == Trigger.APP_OPENED && recording() -> false
            // Left during an attempt. The walk itself is asked for, not the count, or a file that cannot be read
            // would cost an attempt each time. A walk that always fails gets one more for each trigger and no loop.
            previous != null && previous.remembers -> previous.reachedReady && link.outbox.next() != null
            else -> kind == Trigger.WALK_SAVED || hasWaited()
        }

    private fun hasWaited(): Boolean {
        val last = last ?: return true
        return clock.nowMillis() - last.at >= if (last.reachedReady) AFTER_READY_MS else AFTER_FAILURE_MS
    }

    private inner class Attempt {
        // These four are read and written under the lock.
        var stopped = false
        var connection: Connection? = null
        private var ended = false
        private var cancel: (() -> Unit)? = null

        // Only the attempt's thread uses the rest.
        private var passedPairing = false
        private val releases = ArrayDeque<() -> Unit>()

        /**
         * Whether a note left during it only asks for one more, which is not so after a [WatchHandOff.stop]: that
         * forgot the note, so this one is new.
         */
        val remembers get() = passedPairing && !lock.withLock { stopped }

        /** After a ready connection there is no other. */
        val reachedReady get() = lock.withLock { connection?.ready == true }

        fun run() {
            try {
                goOn()
                // Before the key: this clears a pin whose key is gone, and nothing else here does.
                if (!link.status().paired) return
                passedPairing = true
                // Before anything that costs battery.
                val identity = loadIdentity()
                take(wakeLock::acquire) { wakeLock.release() }
                val request = take({ requestWifi(::end) }, WifiRequest::release)
                val network = waitOn(request::cancel) { request.await(NETWORK_MS) } ?: return
                val known = lastAddress()
                if (known == null || !serve(network, known, identity) {}) search(network, known, identity)
            } catch (e: EndedException) {
                // told to end, which is not news
            } finally {
                releaseDownTo(0)
                if (passedPairing) last = Ended(clock.nowMillis(), reachedReady)
            }
        }

        /**
         * From any thread, for a stop and for a network that is lost or on which this watch's address is another. Ends
         * whatever the attempt waits for; its thread then gives everything back.
         */
        fun end() {
            val (cancel, connection) =
                lock.withLock {
                    ended = true
                    cancel to connection
                }
            guarded { cancel?.invoke() }
            connection?.shut()
        }

        private fun lastAddress(): InetSocketAddress? {
            var address: InetSocketAddress? = null
            guarded { address = addresses.get() }
            return address
        }

        /** Dials what discovery finds, each address once. [known] too, if it is found: the phone is there now. */
        private fun search(
            network: WifiNetwork,
            known: InetSocketAddress?,
            identity: Identity,
        ) {
            val held = releases.size
            take(multicastLock::acquire) { multicastLock.release() }
            val until = clock.nowMillis() + SEARCH_MS
            val dialled = mutableSetOf<InetSocketAddress>()
            var discovery: Discovery? = null
            while (clock.nowMillis() < until) {
                val current = discovery ?: take(network::discover, Discovery::stop).also { discovery = it }
                // The start of a run can have used up the rest of the time.
                val limit = (until - clock.nowMillis()).coerceIn(1, NEXT_ADDRESS_MS)
                val address = waitOn(current::cancel) { current.next(limit) }
                if (address == null) {
                    // A new run asks the network again; a running one mostly listens.
                    releaseDownTo(held + 1)
                    discovery = null
                } else if (clock.nowMillis() < until && dialled.add(address)) {
                    val served =
                        serve(network, address, identity) {
                            releaseDownTo(held)
                            // Asked here and not before the releases, which can take a while.
                            if (address != known && !hasEnded()) guarded { addresses.put(address) }
                        }
                    if (served) return
                }
            }
        }

        /**
         * Dials [address] and runs a session there; [onReady] is called when it is ready. It returns once nothing of
         * the connection is left, and says whether it got ready. A throw means that no driver runs.
         */
        private fun serve(
            network: WifiNetwork,
            address: InetSocketAddress,
            identity: Identity,
            onReady: () -> Unit,
        ): Boolean {
            goOn()
            val socket = network.newSocket()
            var started: Connection? = null
            try {
                waitOn(socket::close) { socket.connect(address, DIAL_MS) }
                val connection = Connection(socket, identity)
                // Known before it runs: an end from here on goes to the driver, which hears a close asked for before
                // its start.
                lock.withLock {
                    this.connection = connection
                    if (ended) throw EndedException()
                }
                // Last, because once it has returned only the driver's end may end the connection.
                startDriver(connection.driver)
                started = connection
            } catch (e: IOException) {
                // An end closes the socket under the connect.
                goOn()
                note(e)
            } finally {
                // A driver whose start threw gives no end signal, and leaves the socket to its caller.
                if (started == null) guarded(socket::close)
            }
            return started != null && started.awaitEnd(onReady)
        }

        private fun hasEnded() = lock.withLock { ended }

        private fun goOn() {
            if (hasEnded()) throw EndedException()
        }

        /** Every step that takes something comes through here, so nothing is taken once the attempt was told to end. */
        private fun <T : Any> take(
            take: () -> T,
            release: (T) -> Unit,
        ): T {
            goOn()
            var taken: T? = null
            // Before the take, as it needs memory: a part that is held must have its release.
            releases.addLast { taken?.let(release) }
            return take().also { taken = it }
        }

        private fun releaseDownTo(count: Int) {
            while (releases.size > count) guarded(releases.removeLast())
        }

        /** Runs [wait] where [end] can cut it short with [cancel]. */
        private inline fun <T> waitOn(
            noinline cancel: () -> Unit,
            wait: () -> T,
        ): T {
            lock.withLock {
                if (ended) throw EndedException()
                this.cancel = cancel
            }
            try {
                return wait()
            } finally {
                lock.withLock { this.cancel = null }
            }
        }
    }

    private inner class Connection(
        private val socket: Socket,
        identity: Identity,
    ) : LinkEvents by link.events,
        ActivityOutbox by link.outbox,
        WatchRouteStore {
        // These are read and written under the lock.
        var ready = false
        private var told = false
        private var closed = false
        private var over = false

        val driver =
            SessionDriver(
                socket.getInputStream(),
                socket.getOutputStream(),
                socket::shutdownOutput,
                socket::close,
                clock,
                config,
                log,
                onEnd = { mark { over = true } },
            ) { raw -> newSession(raw, identity, link.pins, this, this, clock, config, this) }

        /**
         * Ends it from any thread. Who unpairs clears the pin and then stops, but the pin is read in the handshake
         * only. So from here on no save of a route, offer of a walk or store of the address begins, whatever had
         * arrived; one that is under way finishes.
         */
        fun shut() {
            lock.withLock { told = true }
            driver.close()
        }

        /**
         * Waits for the driver's end, and says whether the session got ready. [onReady] is called here and not in the
         * event, so that nothing in it can end the session.
         */
        fun awaitEnd(onReady: () -> Unit): Boolean {
            await { ready || closed || over }
            val served = lock.withLock { ready }
            // The driver alone would wait for the end of a silent host's stream, and a host never ready is owed
            // nothing.
            if (served) onReady() else guarded(socket::close)
            await { over }
            return served
        }

        override fun ready() {
            mark { ready = true }
            link.events.ready()
        }

        override fun closedWith(info: CloseInfo) {
            mark { closed = true }
            link.events.closedWith(info)
        }

        /**
         * Nothing for a session that is to close: it looks at the queue once more right after [ready], and a walk
         * offered then would hold up the end, and on a network that is gone count as one the phone did not confirm.
         * Asked again after the read, which can wait for the outbox and takes a whole file.
         */
        override fun next(): ActivityOffer? = if (isTold()) null else link.outbox.next().takeUnless { isTold() }

        /** The phone keeps a route whose save throws, and sends it again. */
        override fun save(offer: RouteOffer): SaveResult {
            if (isTold()) throw IOException("the session is over")
            return link.routes.save(offer)
        }

        private fun isTold() = lock.withLock { told }

        private inline fun mark(what: () -> Unit) =
            lock.withLock {
                what()
                changed.signalAll()
            }

        private inline fun await(condition: () -> Boolean) =
            lock.withLock {
                while (!condition()) changed.awaitUninterruptibly()
            }
    }

    private inline fun guarded(call: () -> Unit) {
        try {
            call()
        } catch (t: Throwable) {
            note(t)
        }
    }

    private fun note(t: Throwable) {
        try {
            log("hand-off: ${t.javaClass.simpleName}")
        } catch (e: Throwable) {
            // what comes after a line matters more than the line
        }
    }

    private companion object {
        // Guesses until a real watch has run them, but for the first: 38 s was measured with the screen off.
        const val NETWORK_MS = 90_000L
        const val DIAL_MS = 5_000
        const val NEXT_ADDRESS_MS = 5_000L
        const val SEARCH_MS = 60_000L

        /** How long [appOpened] leaves the phone alone after an attempt that met it, and after one that did not. */
        const val AFTER_READY_MS = 60_000L
        const val AFTER_FAILURE_MS = 5 * 60_000L
    }
}

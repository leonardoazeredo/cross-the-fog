@file:Suppress("TooGenericExceptionCaught", "SwallowedException")

package codes.madera.crossfog.watch.link

import codes.madera.crossfog.link.ActivityOffer
import codes.madera.crossfog.link.ActivityOutbox
import codes.madera.crossfog.link.ByteStream
import codes.madera.crossfog.link.Clock
import codes.madera.crossfog.link.CloseInfo
import codes.madera.crossfog.link.CloseReason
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
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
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
 * It tries only while the app is in front, which [appOpened] begins and [left] ends: Android can freeze a process that
 * is not, and that keeps its request for Wi-Fi while its own time limits stand still. A walk that was queued and a
 * pairing are tried for whatever the last attempt came to, and with the app away they are owed to the next opening. An
 * opening by itself waits a while after the last attempt, [waitAfterLast], and does nothing during a recording. That
 * wait grows with each miss in a row, and a queued walk and a pairing begin the count anew: their first attempt is
 * often cut short by a screen that goes dark, and the next one must not wait for what was missed on the way home.
 *
 * One attempt at a time, in blocking steps on a daemon thread of its own: is the watch paired, its key, the wake lock,
 * Wi-Fi, the last address that worked, then discovery. A connection counts once it is `ready`; whatever ends one before
 * that means the next address, since a wrong host, a refusal and a lost connection cannot be told apart for sure. The
 * session ends by itself after [LinkConfig.silenceTimeoutMs] with nothing to carry, as the protocol has no message for
 * that. Discovery and the multicast lock are given back as soon as a session is ready. Every way out gives back what is
 * still held, in reverse, and Wi-Fi and the wake lock only once the connection's driver has ended: its last bytes may
 * still be on their way before that.
 *
 * [walkSaved], [paired], [appOpened], [left], [stop] and [forgetPhone] may be called from any thread, but the last one
 * not from the main thread, as it closes a socket there and then. They wait for nothing and never throw: a trigger
 * only leaves a note, and the attempt's thread looks at the pairing, the recording and the queue, any of which can
 * block. Making this class touches none of them either. The parts are called on that thread, but for what
 * [HandOffParts.kt][WifiRequest] says of `cancel`. The link's stores and events are called on the session's thread; the
 * queue is also read on the attempt's, between two attempts.
 *
 * Each attempt of a paired watch ends with one line in the log, once everything is given back. It is the first of these
 * that fits: `closed` and the reason, after a session that got ready; `stopped`; `left`; `network lost`; `no Wi-Fi`;
 * the class of what was thrown; `nothing found`. What is thrown on the way and does not end it has a line of its own.
 * A watch that cannot tell whether it is paired may be, so its attempt ends and counts as that of a paired one.
 *
 * Lock order: [lock] comes last. It is held to look at the fields and to decide, never across a call into a part, a
 * socket, a driver, a store, an event or [log], since each of them can block or come back here. The wait for a driver's
 * end is on a condition of it.
 *
 * @param link gives the process's one [WatchLink]. It may build it, and may throw; called on the attempt's thread.
 * @param loadIdentity this watch's key. It must never make one: a new key would make a stale pin look good for ever.
 * @param requestWifi asks for Wi-Fi for so many milliseconds and returns at once; a throw has taken nothing. What it is
 *   given is to be called, on any thread, when the network that [WifiRequest.await] gave is lost or this watch's
 *   address on it is another, and for nothing else.
 * @param recording whether a walk is being recorded now, or may be: while nobody knows, the answer is yes.
 * @param clock must go on while the watch sleeps.
 * @param log gets a role and the class of what was thrown, or a fixed line, nothing else: a connect error's text holds
 *   the phone's address. Called on any thread.
 */
@Suppress("LongParameterList", "TooManyFunctions")
internal class WatchHandOff(
    private val link: () -> WatchLink,
    private val loadIdentity: () -> Identity,
    private val requestWifi: (limitMs: Int, onLost: () -> Unit) -> WifiRequest,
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
    private enum class Trigger { APP_OPENED, WALK_SAVED, PAIRED }

    /** Why an attempt was told to end. Of two the first counts, however they came. */
    private enum class Told(
        val words: String,
    ) {
        STOPPED("stopped"),
        LEFT("left"),
        LOST("network lost"),
    }

    private class Ended(
        val at: Long,
        val metThePhone: Boolean,
        val waitedOutWifi: Boolean,
    )

    /** Goes no further than [Attempt.run]: the attempt was told to end between two steps. */
    private class EndedException : Exception()

    /** Visible so that a test can see who holds it. */
    internal val lock = ReentrantLock()
    private val changed = lock.newCondition()

    // These seven are read and written under the lock.
    private var inFront = false
    private var noted: Trigger? = null

    /** A walk was queued or a phone paired with the app away, and no attempt has begun since. */
    private var owed = false
    private var forgetAsked = false
    private var running = false
    private var attempt: Attempt? = null
    private var missesInARow = 0

    // Only the attempt's thread uses it, and one is over before the next one starts.
    private var last: Ended? = null

    private val looking = MutableStateFlow<Int?>(null)

    // Only the attempt's thread uses it.
    private var looks = 0

    /**
     * The attempt of a paired watch that runs and has no ready session yet: what the screen is kept on for. A number and
     * not only a yes, as one that follows at once would not be seen as another.
     */
    val look: StateFlow<Int?> = looking.asStateFlow()

    /** A walk was queued: tries whatever the last attempt came to. */
    fun walkSaved() = trigger(Trigger.WALK_SAVED)

    /**
     * A pairing has just worked. An attempt that has not met the phone began with the pairing before, or had given this
     * phone up, so it ends. A new one follows whatever the last came to, also after a session that is ready, which goes
     * on.
     */
    fun paired() = trigger(Trigger.PAIRED)

    /**
     * The app came to the front, or the user looked at it again. It tries unless a recording runs or the last attempt
     * is too fresh: away from home each one costs [WIFI_LIMIT_MS] of Wi-Fi search, while at home a user who opens the
     * phone's app second, or has just sent a route, should not have to wait.
     */
    fun appOpened() = trigger(Trigger.APP_OPENED)

    /** The app is no longer in front. An attempt without a ready session ends, and none begins until [appOpened]. */
    fun left() {
        val ended =
            lock.withLock {
                inFront = false
                // One that has not begun yet finds out as it begins.
                attempt?.takeIf { it.begun && !it.isReady }?.also {
                    if (it.takesNotes) noted = null
                    it.tell(Told.LEFT)
                }
            }
        ended?.end()
    }

    /**
     * Ends the attempt, if any, and forgets the triggers it remembered, so none follows by itself. It does not wait for
     * the end: a ready session still gets its last messages out.
     */
    fun stop() {
        val stopped = lock.withLock { markStopped() }
        stopped?.end()
    }

    /**
     * Another phone was paired, or this one given up: does what [stop] does, and drops what the old phone left, its
     * address and the wait of [appOpened] after its last attempts. Both go on the attempt's thread, once the attempt is
     * over, since that may be storing them now; no other begins before.
     *
     * A pairing with another phone, or a start over, ends a running session at once, also when it was told to close
     * before. This happens here and not on the attempt's thread, which may be giving discovery back or storing an
     * address.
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
        stopped?.cut()
        if (idle) startRun()
    }

    /** Under the lock. */
    private fun markStopped(): Attempt? {
        noted = null
        owed = false
        return attempt?.also { it.tell(Told.STOPPED) }
    }

    private fun trigger(kind: Trigger) {
        var idle = false
        var ended: Attempt? = null
        val connection =
            lock.withLock {
                val isReady = attempt?.isReady == true
                if (kind == Trigger.APP_OPENED) inFront = true else missesInARow = 0
                if (kind == Trigger.PAIRED && !isReady) ended = attempt?.also { it.tell(Told.STOPPED) }
                // With the app away only a session that goes on can still take the walk, and what it leaves is owed.
                if (inFront || isReady) {
                    noted = maxOf(noted ?: kind, kind)
                    idle = takeThread()
                } else {
                    owed = true
                }
                attempt?.connection
            }
        ended?.end()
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
                    lock.withLock { missesInARow = 0 }
                    guarded(addresses::clear)
                } else {
                    val trigger = kind ?: return
                    guarded { if (isDue(trigger, previous)) next.run(trigger) }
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
            kind == Trigger.PAIRED -> true
            kind == Trigger.APP_OPENED && recording() -> false
            // Left during an attempt. The walk itself is asked for, not the count, or a file that cannot be read
            // would cost an attempt each time. A walk that always fails gets one more for each trigger and no loop.
            previous != null && previous.remembers -> previous.isReady && previous.leftAWalk()
            else -> kind == Trigger.WALK_SAVED || lock.withLock { owed } || hasWaited()
        }

    private fun hasWaited(): Boolean {
        val last = last ?: return true
        return clock.nowMillis() - last.at >= waitAfterLast(last)
    }

    /**
     * Worked out at each question, as the count can be set back after that attempt. The wait after [WIFI_LIMIT_MS] with
     * no Wi-Fi is long at once: another attempt would cost all of it again.
     */
    private fun waitAfterLast(last: Ended): Long {
        val misses = lock.withLock { missesInARow }
        return when {
            last.metThePhone -> AFTER_READY_MS
            last.waitedOutWifi || misses > 2 -> AFTER_MORE_MISSES_MS
            misses == 2 -> AFTER_TWO_MISSES_MS
            else -> AFTER_A_MISS_MS
        }
    }

    private inner class Attempt {
        // These four are read and written under the lock.
        var begun = false
            private set
        var told: Told? = null
            private set
        var connection: Connection? = null
            private set
        private var cancel: (() -> Unit)? = null

        // Only the attempt's thread uses the rest.
        private lateinit var link: WatchLink
        private var passedPairing = false
        private var hadNoWifi = false
        private var waitedOutWifi = false
        private val releases = ArrayDeque<() -> Unit>()

        /**
         * Whether a note left now only asks for one more after it, which is not so once it was stopped or left: that
         * forgot the notes, so this one is new. Under the lock.
         */
        val takesNotes get() = told == null || told == Told.LOST

        /** Whether the note that is there after it was left during it. */
        val remembers get() = passedPairing && lock.withLock { takesNotes }

        /** After a ready connection there is no other. */
        val isReady get() = lock.withLock { connection?.ready == true }

        /** After one that got ready only. */
        fun leftAWalk() = link.outbox.next() != null

        fun run(kind: Trigger) {
            if (!lock.withLock { begin(kind) }) return
            var thrown: Throwable? = null
            try {
                meetThePhone()
            } catch (e: EndedException) {
                // told to end, which the line below says
            } catch (t: Throwable) {
                thrown = t
            }
            releaseDownTo(0)
            if (passedPairing) {
                looking.value = null
                last = Ended(clock.nowMillis(), isReady, waitedOutWifi)
                lock.withLock { missesInARow = if (isReady) 0 else missesInARow + 1 }
            }
            say { endLine(thrown) }
        }

        /**
         * One step with [left], so that none begins with the app away. An opening that finds it so is over, and the
         * next one leaves a note of its own. Under the lock.
         */
        private fun begin(kind: Trigger): Boolean {
            // Stopped, as one that has not begun is told nothing else.
            if (told != null) return false
            val isOwed = owed || kind != Trigger.APP_OPENED
            begun = inFront
            owed = !inFront && isOwed
            // Once more: the end of the attempt before can have been counted after the walk was saved.
            if (isOwed) missesInARow = 0
            return begun
        }

        private fun meetThePhone() {
            link = link()
            // True before the look, which throws when nobody can tell, as with a pin whose key is not there. The look
            // comes before the key, which a watch that is not paired need not have.
            passedPairing = true
            passedPairing = link.isPaired()
            if (!passedPairing) return
            looking.value = ++looks
            // Before anything that costs battery.
            val identity = loadIdentity()
            take(wakeLock::acquire) { wakeLock.release() }
            val asked = clock.nowMillis()
            val request = take({ requestWifi(WIFI_LIMIT_MS, ::lost) }, WifiRequest::release)
            val network = waitOn(request::cancel, request::await)
            if (network == null) {
                // A wait that was cut short says nothing of the network.
                goOn()
                hadNoWifi = true
                // Android can say sooner that there is none, and that has cost little.
                waitedOutWifi = clock.nowMillis() - asked >= WIFI_LIMIT_MS
                return
            }
            val known = lastAddress()
            if (known == null || !serve(network, known, identity) {}) search(network, known, identity)
        }

        /** Null for a watch that is not paired, unless something was thrown. */
        private fun endLine(thrown: Throwable?): String? {
            val (told, connection) = lock.withLock { told to connection }
            return when {
                isReady -> "hand-off: closed ${connection?.closedFor ?: CloseReason.CALL_FAILED}"
                passedPairing && told != null -> "hand-off: ${told.words}"
                hadNoWifi -> "hand-off: no Wi-Fi"
                thrown != null -> "hand-off: ${thrown.javaClass.simpleName}"
                passedPairing -> "hand-off: nothing found"
                else -> null
            }
        }

        /** Under the lock. Nothing is taken from here on, and [end] is to follow once the lock is free. */
        fun tell(why: Told) {
            told = minOf(told ?: why, why)
        }

        private fun lost() {
            lock.withLock { tell(Told.LOST) }
            end()
        }

        /**
         * From any thread, for a stop, an app that was left and a network that is lost or on which this watch's address
         * is another. Ends whatever the attempt waits for; its thread then gives everything back.
         */
        fun end() {
            val (cancel, connection) = lock.withLock { cancel to connection }
            guarded { cancel?.invoke() }
            connection?.driver?.close()
        }

        /** After [end], and whatever told the attempt to end before. */
        fun cut() {
            lock.withLock { connection }?.cut()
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
                            // Asked here and not before the releases, which can take a while. The phone answered on it
                            // also when the network is lost by now, but after a stop it may be the old phone's.
                            if (address != known && !isStopped()) guarded { addresses.put(address) }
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
                val connection = Connection(this, link, socket, identity)
                // Known before it runs: an end from here on goes to the driver, which hears a close asked for before
                // its start.
                lock.withLock {
                    goOn()
                    this.connection = connection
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

        private fun isStopped() = lock.withLock { told == Told.STOPPED }

        private fun goOn() {
            if (lock.withLock { told != null }) throw EndedException()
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
                goOn()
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
        private val attempt: Attempt,
        private val link: WatchLink,
        private val socket: Socket,
        identity: Identity,
    ) : LinkEvents by link.events,
        ActivityOutbox by link.outbox,
        WatchRouteStore {
        // These are read and written under the lock.
        var ready = false
            private set
        private var reason: CloseReason? = null
        private var over = false
        private var isCut = false

        /** Null as long as nothing was said, which is for good when the session broke at its very end. */
        val closedFor get() = lock.withLock { reason }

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
         * Who unpairs clears the pin and then stops, but the pin is read in the handshake only. So once the attempt was
         * told to end no save of a route or offer of a walk begins, whatever had arrived; one that is under way
         * finishes.
         */
        private fun isTold() = lock.withLock { attempt.told != null }

        /**
         * Waits for the driver's end, and says whether the session got ready. [onReady] is called here and not in the
         * event, so that nothing in it can end the session.
         */
        fun awaitEnd(onReady: () -> Unit): Boolean {
            await { ready || reason != null || over }
            val served = lock.withLock { ready }
            // The driver alone would wait for the end of a silent host's stream, and a host never ready is owed
            // nothing.
            if (served) onReady() else guarded(socket::close)
            await { over }
            return served
        }

        /** Ends it by a TCP reset. To follow the driver's own close. */
        fun cut() {
            lock.withLock { isCut = true }
            try {
                socket.setSoLinger(true, 0)
            } catch (e: IOException) {
                // One that is over has closed it already.
                if (!socket.isClosed) note(e)
            }
            guarded(socket::close)
        }

        /**
         * One that gets here from bytes that had arrived when the attempt was told to end is not ready: it would hold
         * Wi-Fi until the phone has closed its end too.
         */
        override fun ready() {
            mark { ready = !isTold() }
            looking.value = null
            link.events.ready()
        }

        override fun closedWith(info: CloseInfo) {
            // A session that was cut in the middle of a write says that the write failed, and that would count against
            // the walk.
            val known = if (lock.withLock { isCut }) info.copy(reason = CloseReason.LOCAL) else info
            mark { reason = known.reason }
            link.events.closedWith(known)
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

    private fun note(t: Throwable) = say { "hand-off: ${t.javaClass.simpleName}" }

    private inline fun say(line: () -> String?) {
        try {
            line()?.let(log)
        } catch (e: Throwable) {
            // what comes after a line matters more than the line
        }
    }

    private companion object {
        // Guesses until a real watch has run them.
        const val DIAL_MS = 5_000
        const val NEXT_ADDRESS_MS = 5_000L
        const val SEARCH_MS = 60_000L

        /**
         * How long [appOpened] leaves the phone alone after an attempt that met it, and after so many in a row that did
         * not. The first is short for a user who opens the watch's app first and the phone's second.
         */
        const val AFTER_READY_MS = 60_000L
        const val AFTER_A_MISS_MS = 15_000L
        const val AFTER_TWO_MISSES_MS = 60_000L
        const val AFTER_MORE_MISSES_MS = 5 * 60_000L
    }
}

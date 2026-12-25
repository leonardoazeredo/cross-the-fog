@file:Suppress("TooGenericExceptionCaught")

package codes.madera.crossfog.watch.link

import codes.madera.crossfog.link.ByteStream
import codes.madera.crossfog.link.Clock
import codes.madera.crossfog.link.CloseInfo
import codes.madera.crossfog.link.CloseReason
import codes.madera.crossfog.link.Identity
import codes.madera.crossfog.link.LinkConfig
import codes.madera.crossfog.link.LinkEvents
import codes.madera.crossfog.link.PairingOffer
import codes.madera.crossfog.link.PinStore
import codes.madera.crossfog.link.SecureSession
import codes.madera.crossfog.link.SessionDriver
import codes.madera.crossfog.link.Sessions
import codes.madera.crossfog.link.spkiHash
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.IOException
import java.net.Inet4Address
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.security.Signature
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

internal typealias NewPairingSession =
    (ByteStream, Identity, PairingOffer, PinStore, Clock, LinkConfig, LinkEvents) -> SecureSession

/**
 * One request for Wi-Fi, made by asking for it, and this watch's own address there. [await] is called on the attempt's
 * thread. The others return at once; [cancel] comes from any thread, ends the wait or one that begins later with
 * nothing, and does nothing once the request was given back.
 */
internal interface PairingWifi {
    /** Null when there was none within the limit the request was made with. */
    fun await(): Inet4Address?

    fun cancel()

    fun release()
}

/**
 * Pairs this watch with a phone: shows a one-time code, listens for the phone that scanned it and stores its key.
 *
 * One attempt at a time, in blocking steps on a daemon thread: the key, Wi-Fi, a server socket on the watch's own
 * address there, then one connection after the other until the code is used, spoiled or too old. Any host on the
 * network can connect, so one that never says hello changes nothing on the screen and is cut early, and the tries are
 * counted for the code and not for a host. The end of the window is looked at only between two connections, so it
 * cannot cut a pairing whose code was accepted.
 *
 * [open], [again], [startOver], [leave] and [leaveUnlessEnded] may be called from any thread. They wait for nothing and
 * never throw: the main thread calls them, [leave] at every start of the app. So neither they nor making this class
 * touch the link, the Keystore or the network; [pins] is called on the attempt's thread.
 *
 * Whoever calls them, the session's thread and the attempt's thread meet in [current], which only changes under [lock]:
 *
 * - only the current attempt changes [state], looked at and written in one step;
 * - an attempt that is no longer current stores no pin and removes none, unless its store was asked before.
 *
 * What an attempt that was left had already begun to store or remove is done, and [phoneReplaced] still hears of it.
 * The [PairingOffer] is not thread-safe: the session's thread uses it during a connection, and the attempt's thread
 * only before the first one and after a driver's end.
 *
 * Lock order: [lock] comes last. It is held to look at the fields and to decide, never across a call into a part, a
 * socket, a driver, a store or [log], since each of them can block or come back here.
 *
 * @param pins gives the pin store of the process's one [WatchLink]. It may build the link, and may throw.
 * @param identity this watch's key. One is made only after it was said to be absent, or with no pin stored.
 * @param requestWifi asks for Wi-Fi for so many milliseconds and returns at once; a throw has taken nothing. What it is
 *   given is to be called, on any thread, when the address that [PairingWifi.await] gave is no longer this watch's.
 * @param phoneReplaced the stored pin was removed by [startOver], or is, or after a failed write may be, another
 *   phone's than before. Called on the attempt's or the session's thread, so it must return at once.
 * @param clock must go on while the watch sleeps.
 * @param log gets a role and the class of what was thrown, or a fixed line, nothing else: an error's text can hold an
 *   address. Called on any thread.
 * @param acceptMs how long the attempt may take to see that it was left, lost its network or ran out of time.
 * @param listen opens the server socket. Never on all addresses: the link goes over a local transport only.
 * @param hint how the phone reaches that socket, as [codes.madera.crossfog.link.QrPayload] takes it.
 */
@Suppress("LongParameterList", "TooManyFunctions")
internal class WatchPairing(
    private val pins: () -> PinStore,
    private val identity: LinkIdentity,
    private val requestWifi: (limitMs: Int, onLost: () -> Unit) -> PairingWifi,
    private val phoneReplaced: () -> Unit,
    private val clock: Clock,
    private val log: (String) -> Unit,
    private val config: LinkConfig = LIMITS,
    private val acceptMs: Int = ACCEPT_MS,
    private val listen: (Inet4Address) -> ServerSocket = { ServerSocket(0, BACKLOG, it) },
    private val hint: (ServerSocket) -> String = { "tcp:${it.inetAddress.hostAddress}:${it.localPort}" },
    private val newSession: NewPairingSession = Sessions::pairingWatch,
    private val startDriver: (SessionDriver) -> Unit = SessionDriver::start,
    private val startThread: (() -> Unit) -> Unit = { Thread(it, "link-pairing").apply { isDaemon = true }.start() },
) {
    /** Goes no further than [Attempt.run]: the attempt was left between two steps. */
    private class LeftException : Exception()

    /** What became of the pin store's one write. */
    private enum class Write { NONE, ASKED, DONE }

    /** Visible so that a test can see who holds it. */
    internal val lock = ReentrantLock()
    private val changed = lock.newCondition()

    // Both, and the state, are written under the lock.
    private var current: Attempt? = null
    private var running = false

    private val published = MutableStateFlow<PairingState>(PairingState.Idle)
    val state: StateFlow<PairingState> = published.asStateFlow()

    // Written by the attempt's thread alone, of which there is one at a time.
    private val ends = MutableStateFlow(0)

    /**
     * How many attempts have ended or were left, and have done all they will do. The stored pin can change until then,
     * also when [state] says nothing of it: a leave waits for nothing, and an attempt that fails may have cleared one.
     */
    val attemptsOver: StateFlow<Int> = ends.asStateFlow()

    /** Starts an attempt, from [PairingState.Idle] only. */
    fun open() = begin { it == PairingState.Idle }

    /** Starts another attempt, with another code, once one has ended. */
    fun again() = begin { it is PairingState.Ended }

    /**
     * Gives up the stored pairing for a key that was not usable twice in a row, and pairs as a watch with no pin does,
     * which makes a new key. Only from the state that says so.
     */
    fun startOver() = begin(removePin = true) { it == PairingState.KeyUnusable(again = true) }

    /** Ends everything. A pairing whose store was already asked to write still gets its last message out. */
    fun leave() = leaveFrom { true }

    /** [leave], but how an attempt has ended stays, for a user who comes back to it. */
    fun leaveUnlessEnded() = leaveFrom { it !is PairingState.Ended }

    private inline fun leaveFrom(from: (PairingState) -> Boolean) {
        val left =
            lock.withLock {
                if (!from(published.value)) return
                current.also {
                    // First: who hears of the state may open again from there, and that attempt is not the one left.
                    current = null
                    published.value = PairingState.Idle
                }
            }
        left?.end()
    }

    private inline fun begin(
        removePin: Boolean = false,
        from: (PairingState) -> Boolean,
    ) {
        val idle =
            lock.withLock {
                val last = published.value
                if (!from(last)) return
                current = Attempt(removePin, keyWasUnusable = last is PairingState.KeyUnusable)
                published.value = PairingState.Starting
                !running.also { running = true }
            }
        // Else the thread takes the attempt once the one before it has given everything back.
        if (!idle) return
        try {
            startThread(::run)
        } catch (t: Throwable) {
            stopRunning(t)
        }
    }

    // Nothing may get out of this thread: on Android that ends the process, which may be recording a walk.
    private fun run() {
        try {
            while (true) {
                val next = lock.withLock { takeNext() } ?: return
                next.run()
            }
        } catch (t: Throwable) {
            stopRunning(t)
        }
    }

    /** One step, so that a new attempt finds either a thread that will take it or none. Under the lock. */
    private fun takeNext(): Attempt? =
        current?.takeUnless { it.begun }.also {
            it?.begun = true
            running = it != null
        }

    private fun stopRunning(why: Throwable) {
        lock.withLock {
            running = false
            if (current != null && published.value !is PairingState.Ended) published.value = PairingState.Failed
        }
        note(why)
    }

    /** The code on the screen, and when the attempt stops offering it. */
    private class Offered(
        val offer: PairingOffer,
        val code: PairingCode,
        val until: Long,
    )

    private inner class Attempt(
        private val removePin: Boolean,
        private val keyWasUnusable: Boolean,
    ) {
        // These four are read and written under the lock.
        var begun = false
        private var lost = false
        private var wifi: PairingWifi? = null
        private var connection: Connection? = null

        // Only the attempt's thread uses it.
        private var server: ServerSocket? = null

        private val isLeft get() = lock.withLock { current !== this }
        private val isLost get() = lock.withLock { lost }

        fun run() {
            var outcome: PairingState.Ended? = null
            try {
                outcome =
                    try {
                        pair()
                    } catch (ignored: LeftException) {
                        null
                    } catch (t: Throwable) {
                        note(t)
                        PairingState.Failed
                    }
                outcome?.let(::publish)
            } finally {
                giveBack()
                ends.value++
            }
            say { "pairing ended: ${outcome ?: "left"}" }
        }

        /** From any thread. Ends whatever the attempt waits for; its thread then gives everything back. */
        fun end() {
            val (wifi, connection) = lock.withLock { wifi to connection }
            guarded { wifi?.cancel() }
            connection?.driver?.close()
        }

        /** No driver runs by now: [serve] returns after its end. */
        private fun giveBack() {
            guarded { server?.close() }
            guarded { lock.withLock { wifi }?.release() }
        }

        @Suppress("ReturnCount")
        private fun pair(): PairingState.Ended {
            val pins = pins()
            goOn()
            if (removePin) {
                pins.clear()
                // Before another look: the old phone's address must not outlive its pin.
                guarded(phoneReplaced)
                goOn()
            }
            // Outside anything that catches: a pin that cannot be read is not one that is not there.
            val isPaired = pins.get() != null
            // An attempt that was left meanwhile must not clear the pin or make a key.
            goOn()
            val key = if (isPaired) keyBesideAPin(pins) else identity.withoutAPin(::keyNotUsable)
            goOn()
            if (key == null) return PairingState.KeyUnusable(again = keyWasUnusable)
            val wifi =
                requestWifi(NETWORK_MS) {
                    lock.withLock {
                        lost = true
                        changed.signalAll()
                    }
                }
            // Known before the wait, so that an end finds it or is found by the look after it.
            lock.withLock { this.wifi = wifi }
            goOn()
            val address = wifi.await()
            goOn()
            if (address == null) return PairingState.NoWifi
            return try {
                serveOn(address, key, pins)
            } catch (e: IOException) {
                note(e)
                // An address that has gone takes the socket on it along.
                val isGone = isLostSoon()
                goOn()
                if (isGone) PairingState.NoWifi else PairingState.Failed
            }
        }

        private fun keyBesideAPin(pins: PinStore): Identity? =
            identity.besideAPin(
                pins,
                cleared = { say { "pairing cleared: its key is gone" } },
                notUsable = ::keyNotUsable,
            )

        /** The socket can fail before Android says that the address is gone, so this waits as long as one accept. */
        private fun isLostSoon(): Boolean =
            lock.withLock {
                var left = TimeUnit.MILLISECONDS.toNanos(acceptMs.toLong())
                while (!lost && left > 0) left = changed.awaitNanos(left)
                lost
            }

        /** Shows a code for [address] and serves whoever connects there, until something ends the attempt. */
        private fun serveOn(
            address: Inet4Address,
            key: Identity,
            pins: PinStore,
        ): PairingState.Ended {
            val server = listen(address).also { this.server = it }
            server.soTimeout = acceptMs
            // Before the offer, so that a code that is too old for the offer is so for this attempt too.
            val until = clock.nowMillis() + config.pairingWindowMs
            val offer = PairingOffer(clock, config)
            val offered = Offered(offer, PairingCode(offer.payload(key.spkiHash(), hint(server)).encode()), until)
            publish(PairingState.Showing(offered.code))
            while (true) {
                goOn()
                val ended =
                    when {
                        isLost -> PairingState.NoWifi
                        clock.nowMillis() >= until -> PairingState.Expired
                        else -> serveNext(server, offered) { Connection(it, key, offer, pins) }
                    }
                if (ended != null) return ended
            }
        }

        /** One wait for a connection and, when one came, all of it. Null when the attempt goes on. */
        private fun serveNext(
            server: ServerSocket,
            offered: Offered,
            connect: (Socket) -> Connection,
        ): PairingState.Ended? {
            val socket =
                try {
                    server.accept()
                } catch (ignored: SocketTimeoutException) {
                    return null
                }
            val next = serve(socket, server, connect).outcome(offered)
            // A connection that was cut because the attempt was left did not fail.
            if (next != PairingState.Paired) goOn()
            return when {
                next is PairingState.Ended -> next
                // Before the code is shown again: it names an address that is gone.
                isLost -> PairingState.NoWifi
                else -> null.also { next?.let(::publish) }
            }
        }

        /** Runs one connection to the end of its driver. A throw means that no driver runs. */
        private fun serve(
            socket: Socket,
            server: ServerSocket,
            connect: (Socket) -> Connection,
        ): Connection {
            val connection =
                try {
                    connect(socket).also {
                        // Known before it runs: an end from here on goes to the driver, which hears a close asked for
                        // before its start.
                        lock.withLock { this.connection = it }
                        goOn()
                        // Last, because once it has returned only the driver's end may end the connection.
                        startDriver(it.driver)
                    }
                } catch (t: Throwable) {
                    // A driver whose start threw gives no end signal, and leaves the socket to its caller.
                    guarded(socket::close)
                    throw t
                }
            connection.awaitEnd(server)
            return connection
        }

        private fun goOn() {
            if (isLeft) throw LeftException()
        }

        private fun publish(next: PairingState) =
            lock.withLock {
                if (current === this) published.value = next
            }

        /**
         * One phone, or a stranger. It stands between the session and the pin store: no pin comes after the attempt was
         * left.
         */
        private inner class Connection(
            private val socket: Socket,
            key: Identity,
            offer: PairingOffer,
            private val pins: PinStore,
        ) : LinkEvents,
            PinStore by pins {
            // These are read and written under the lock.
            private var ready = false
            private var reason: CloseReason? = null
            private var write = Write.NONE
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
                ) { raw -> newSession(raw, key, offer, this, clock, config, this) }

            override fun ready() =
                mark {
                    ready = true
                    publish(PairingState.Pairing)
                }

            override fun closed(
                reason: CloseReason,
                itemId: String?,
            ) = Unit

            /** The last message may still be on its way, but nothing that comes of it changes what is stored here. */
            override fun closedWith(info: CloseInfo) =
                mark {
                    reason = info.reason
                    if (write == Write.DONE) publish(PairingState.Paired)
                }

            /**
             * Writes outside the lock, so that nobody who leaves waits for the disk. It throws once the attempt was
             * left, because a return would end the session as paired.
             */
            override fun put(pin: ByteArray) {
                lock.withLock {
                    if (isLeft) throw IOException("the pairing is over")
                    write = Write.ASKED
                }
                try {
                    replace(pin)
                } catch (e: Exception) {
                    // The session makes one word of it. An Error goes through to the driver, which says so itself.
                    note(e)
                    throw e
                }
                lock.withLock { write = Write.DONE }
            }

            private fun replace(pin: ByteArray) {
                val before = pins.get()
                try {
                    pins.put(pin)
                } finally {
                    // Also after a throw: a store can fail after its rename.
                    if (!pin.contentEquals(before)) guarded(phoneReplaced)
                }
            }

            fun awaitEnd(server: ServerSocket) {
                await { reason != null || over }
                val (served, last) = lock.withLock { ready to (write == Write.DONE || isLeft) }
                // The driver alone would wait for the end of a silent host's stream, and with it the phone in the
                // backlog. One that was ready may be the phone, which still needs the last message.
                if (!served) guarded(socket::close)
                // All that the session tells of what it caught. Without one the driver has said the class.
                lock.withLock { reason }?.takeIf { it != CloseReason.PAIRING_COMPLETE }?.let {
                    say { if (served) "pairing ready, then: $it" else "pairing never ready: $it" }
                }
                if (last) guarded(server::close)
                // Its last bytes may still be on their way.
                await { over }
            }

            /** What the state becomes, once the driver has ended; null when it stays. */
            fun outcome(offered: Offered): PairingState? =
                lock.withLock {
                    val open = offered.offer.isOpen
                    val late = clock.nowMillis() >= offered.until
                    val refused = reason == CloseReason.PAIRING_REFUSED
                    when {
                        write == Write.DONE -> PairingState.Paired
                        write == Write.ASKED -> PairingState.Failed
                        refused && open -> PairingState.Showing(offered.code, PairingNotice.WRONG_CODE)
                        refused -> if (late) PairingState.Expired else PairingState.TooManyTries
                        open && !ready -> null
                        open && reason != null -> PairingState.Showing(offered.code, PairingNotice.CONNECTION_LOST)
                        late -> PairingState.Expired
                        // A spent code whose pairing was cut, or a driver that ended without a word.
                        else -> PairingState.Failed
                    }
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
    }

    private inline fun guarded(call: () -> Unit) {
        try {
            call()
        } catch (t: Throwable) {
            note(t)
        }
    }

    private fun note(t: Throwable) = say { "pairing: ${t.javaClass.simpleName}" }

    private fun keyNotUsable(e: Exception) = say { "pairing key not usable: ${e.javaClass.simpleName}" }

    private inline fun say(line: () -> String) {
        try {
            log(line())
        } catch (ignored: Throwable) {
            // what comes after a line matters more than the line
        }
    }

    internal companion object {
        /**
         * Shorter than a normal session's: a host that says nothing is cut after 4 s, and one that finishes the
         * handshake and then says no hello after 7 s, less than the 10 s that the phone behind it waits for its own
         * handshake. Guesses until a real watch has run them.
         */
        val LIMITS =
            LinkConfig(
                handshakeTimeoutMs = 4_000,
                helloTimeoutMs = 3_000,
                confirmTimeoutMs = 5_000,
                closeTimeoutMs = 5_000,
            )

        /** 38 s was measured for a watch with its screen off. */
        const val NETWORK_MS = 90_000
        const val ACCEPT_MS = 1_000
        const val BACKLOG = 4
    }
}

/**
 * The key, once it has signed. From Android 12 on a load reads only what is stored about a key and does not open it, so
 * a broken one would be found out by each phone's handshake alone, with the code still up. Also with no pin stored, or
 * starting over would end with the same key.
 */
internal fun LinkIdentity.loadAndTry(): Identity =
    load().also {
        Signature.getInstance("SHA256withECDSA").run {
            initSign(it.key)
            sign()
        }
    }

/**
 * The key when no pin is stored: one that is there but does not load or sign is replaced, since a process killed while
 * the first key was made (Android 10 and 11) leaves a key without a certificate, which would fail every pairing from
 * then on. Nothing on this watch relies on a key with no pin beside it, and no pin can come meanwhile: only the one
 * running attempt stores one. A Keystore that is down fails at the making too. An [Error] says nothing of the key, so
 * it makes none.
 */
private inline fun LinkIdentity.withoutAPin(notUsable: (Exception) -> Unit): Identity {
    val found =
        try {
            if (isPresent()) loadAndTry() else null
        } catch (e: Exception) {
            notUsable(e)
            return replace()
        }
    return found ?: make()
}

/**
 * The key when a pin is stored, or null when the look for it, its load or its first use throws. From Android 12 on the
 * look throws for a key that is there and broken, as it does for a Keystore that is down, so the two cannot be told
 * apart. Only an "absent" may lead to a new key here. A load that finds none after a "present" is a Keystore that
 * failed, and a new key would replace a good one and leave the old pin reading as paired. An [Error] says nothing of
 * the key.
 *
 * An old pin whose key is absent is cleared: without the key it is a pairing in name only, and the key made next would
 * make it read as a working one. Throws, and so ends the attempt before a key is made, when the clear fails. On Android
 * 10 and 11 a Keystore that cannot be reached does not throw but reads as one without the key, and the pin goes.
 */
private inline fun LinkIdentity.besideAPin(
    pins: PinStore,
    cleared: () -> Unit,
    notUsable: (Exception) -> Unit,
): Identity? {
    // Kept apart from what the clear throws, which says nothing of the key.
    var lookFailed: Exception? = null
    val isAbsent =
        pins.clearIfStale {
            try {
                !isPresent()
            } catch (e: Exception) {
                lookFailed = e
                false
            }
        }
    if (isAbsent) {
        cleared()
        return make()
    }
    return try {
        lookFailed?.let { throw it }
        loadAndTry()
    } catch (e: Exception) {
        notUsable(e)
        null
    }
}

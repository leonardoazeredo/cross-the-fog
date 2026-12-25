package codes.madera.crossfog.watch.link

import java.net.InetSocketAddress
import java.net.Socket

/*
 * What WatchHandOff needs from Android. All of it is called on the attempt's own thread, except each `cancel`, which
 * any thread may call. A `cancel` ends the wait beside it, and one that begins later, at once and with nothing. It does
 * not block, gives nothing back, and does nothing once the part was given back.
 *
 * Only `await` and `next` may wait, and the address store for a small file. Everything else returns at once, the
 * releases above all: a stop cannot cut those short.
 */

/** One request for Wi-Fi, made by asking for it. */
internal interface WifiRequest {
    /**
     * The network, or null when none came within the limit the request was made with, or Android said before its end
     * that there will be none. One that comes later is nobody's: [release] gives it back too.
     */
    fun await(): WifiNetwork?

    fun cancel()

    fun release()
}

/** Wi-Fi while its request is held. */
internal interface WifiNetwork {
    /**
     * A socket bound to this network and not connected yet, so that a stop can close it while it connects. Its
     * descriptor exists, as after `Network.bindSocket`: one that `connect` has to make can outlive a `close` that comes
     * just then.
     */
    fun newSocket(): Socket

    /** Starts to look for phones on this network. A throw has started nothing. */
    fun discover(): Discovery
}

/** One run of discovery. */
internal interface Discovery {
    /**
     * An address this run has not given yet, or null when none came within [limitMs]. It must not answer null sooner,
     * also when discovery cannot run: the next run starts at once.
     */
    fun next(limitMs: Long): InetSocketAddress?

    fun cancel()

    fun stop()
}

/** A lock on something that costs battery. An [acquire] that throws has taken nothing. */
internal interface HeldLock {
    fun acquire()

    fun release()
}

/** The last address the phone answered on. Each call reads or writes a small file. */
internal interface AddressStore {
    /** Null also when the stored one cannot be read. */
    fun get(): InetSocketAddress?

    fun put(address: InetSocketAddress)

    /** One that is not there is no error. */
    fun clear()
}

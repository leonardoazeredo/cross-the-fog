package codes.madera.crossfog.watch.link

import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.SystemClock
import codes.madera.crossfog.link.Clock
import java.net.Inet4Address
import java.net.InetAddress
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** Goes on while the watch sleeps, and does not jump when the time is set. */
internal object ElapsedClock : Clock {
    override fun nowMillis() = SystemClock.elapsedRealtime()
}

/** This watch's own address on a Wi-Fi network. [N] is Android's `Network`, which no JVM test can make. */
internal class WifiAddress<N : Any>(
    val network: N,
    val address: Inet4Address,
)

/**
 * Turns what Android says of one request for Wi-Fi into one answer. Every method may be called from any thread.
 *
 * @param limitMs also bounds the wait for an address: Android's own limit ends when the network is there.
 * @param onLost called at most once, when what [await] gave is no longer so. Not under a lock of this class.
 */
internal class WifiAnswer<N : Any>(
    private val limitMs: Long,
    private val onLost: () -> Unit,
) {
    private val lock = ReentrantLock()
    private val changed = lock.newCondition()

    // These are read and written under the lock.
    private var held: WifiAddress<N>? = null
    private var given = false
    private var over = false

    /** The addresses this watch has on [network] now. Another network than before has taken its place. */
    fun addressesAre(
        network: N,
        addresses: List<InetAddress>,
    ) {
        val address = ownAddress(addresses)?.let { WifiAddress(network, it) }
        if (lock.withLock { change(address) }) onLost()
    }

    fun lost(network: N) {
        // One that was replaced already is no news.
        if (lock.withLock { held?.network == network && change(null) }) onLost()
    }

    /** Whether what [await] gave has just stopped being so. Under the lock. */
    private fun change(to: WifiAddress<N>?): Boolean {
        if (held?.network == to?.network && held?.address == to?.address) return false
        held = to
        changed.signalAll()
        return (given && !over).also { if (it) over = true }
    }

    /** Null when no network with an address came in time, and after a [cancel]. */
    fun await(): WifiAddress<N>? =
        lock.withLock {
            var left = TimeUnit.MILLISECONDS.toNanos(limitMs)
            while (!over && held == null && left > 0) left = changed.awaitNanos(left)
            held.takeUnless { over }?.also { given = true }
        }

    /** Ends the wait, or one that begins later, and [onLost] is not called any more. */
    fun cancel() =
        lock.withLock {
            over = true
            changed.signalAll()
        }
}

/** The first IPv4 address another device on the network can reach, which is all the pairing code has room for. */
internal fun ownAddress(addresses: List<InetAddress>): Inet4Address? =
    addresses.filterIsInstance<Inet4Address>().firstOrNull {
        !it.isLoopbackAddress && !it.isLinkLocalAddress && !it.isAnyLocalAddress
    }

/**
 * Holds Wi-Fi from its making until [release]. It asks for a Wi-Fi network and nothing more: one without internet will
 * do, and the default network never does, which can be Bluetooth through the phone.
 */
internal class WifiHold(
    private val manager: ConnectivityManager,
    limitMs: Int,
    onLost: () -> Unit,
) : PairingWifi {
    private val answer = WifiAnswer<Network>(limitMs.toLong(), onLost)
    private var released = false

    private val callback =
        object : ConnectivityManager.NetworkCallback() {
            // It follows each onAvailable. Asking for the properties in there would be a race.
            override fun onLinkPropertiesChanged(
                network: Network,
                linkProperties: LinkProperties,
            ) = answer.addressesAre(network, linkProperties.linkAddresses.map { it.address })

            override fun onLost(network: Network) = answer.lost(network)

            override fun onUnavailable() = answer.cancel()
        }

    init {
        val wifi = NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI).build()
        manager.requestNetwork(wifi, callback, limitMs)
    }

    /** With the network, for who dials instead of listening. */
    fun awaitNetwork(): WifiAddress<Network>? = answer.await()

    override fun await(): Inet4Address? = awaitNetwork()?.address

    override fun cancel() = answer.cancel()

    /** Once, also when none came: Android knows the callback until then. */
    override fun release() {
        answer.cancel()
        if (synchronized(this) { released.also { released = true } }) return
        manager.unregisterNetworkCallback(callback)
    }
}

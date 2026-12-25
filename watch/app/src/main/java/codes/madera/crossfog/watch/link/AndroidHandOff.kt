package codes.madera.crossfog.watch.link

import android.content.Context
import android.net.Network
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.PowerManager
import codes.madera.crossfog.link.PhoneService
import codes.madera.crossfog.watch.core.service.transfer.runtime.TransferLockManager
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.Executor

internal class AndroidWifiRequest(
    private val hold: WifiHold,
    private val startDiscovery: (Network) -> Discovery,
) : WifiRequest {
    override fun await(): WifiNetwork? = hold.awaitNetwork()?.let { BoundToWifi(it.network) }

    override fun cancel() = hold.cancel()

    override fun release() = hold.release()

    private inner class BoundToWifi(
        private val network: Network,
    ) : WifiNetwork {
        // Bound as it is made, so its descriptor exists.
        override fun newSocket(): Socket = network.socketFactory.createSocket()

        override fun discover(): Discovery = startDiscovery(network)
    }
}

/** One run of Android's discovery, begun by its making. It goes by the type alone, as Android can rename a service. */
internal class NsdDiscovery(
    private val manager: NsdManager,
    network: Network,
    private val log: (String) -> Unit,
) : Discovery {
    private val services = FoundServices(::lookUp, log)

    // Android calls these on a thread of its own, which nothing here holds up.
    private val listener =
        object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(serviceType: String) = Unit

            override fun onServiceFound(service: NsdServiceInfo) = services.found(service)

            override fun onServiceLost(service: NsdServiceInfo) = Unit

            override fun onDiscoveryStopped(serviceType: String) = Unit

            override fun onStartDiscoveryFailed(
                serviceType: String,
                errorCode: Int,
            ) = log("hand-off: discovery failed")

            override fun onStopDiscoveryFailed(
                serviceType: String,
                errorCode: Int,
            ) = Unit
        }

    init {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            manager.discoverServices(PhoneService.TYPE, NsdManager.PROTOCOL_DNS_SD, network, onItsThread, listener)
        } else {
            manager.discoverServices(PhoneService.TYPE, NsdManager.PROTOCOL_DNS_SD, listener)
        }
    }

    override fun next(limitMs: Long): InetSocketAddress? = services.next(limitMs)

    override fun cancel() = services.cancel()

    override fun stop() {
        services.stop()
        ifStillKnown { manager.stopServiceDiscovery(listener) }
    }

    // What is to be used instead came with Android 14.
    @Suppress("DEPRECATION")
    private fun lookUp(
        service: NsdServiceInfo,
        answer: (List<InetAddress>?, Int) -> Unit,
    ): () -> Unit {
        val listener =
            object : NsdManager.ResolveListener {
                override fun onServiceResolved(resolved: NsdServiceInfo) = answer(addressesOf(resolved), resolved.port)

                override fun onResolveFailed(
                    service: NsdServiceInfo,
                    errorCode: Int,
                ) = answer(null, 0)
            }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            manager.resolveService(service, onItsThread, listener)
        } else {
            manager.resolveService(service, listener)
        }
        return {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                ifStillKnown { manager.stopServiceResolution(listener) }
            }
        }
    }

    private fun addressesOf(service: NsdServiceInfo): List<InetAddress> =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            service.hostAddresses
        } else {
            @Suppress("DEPRECATION")
            listOfNotNull(service.host)
        }

    /** Android throws for a listener it has dropped: that of a start that failed or, just now, of an answer. */
    private inline fun ifStillKnown(stop: () -> Unit) {
        try {
            stop()
        } catch (ignored: IllegalArgumentException) {
            // nothing runs
        }
    }

    private companion object {
        val onItsThread = Executor(Runnable::run)
    }
}

/** For the attempt's thread, and only one attempt runs at a time. */
internal class AttemptWakeLock(
    private val locks: TransferLockManager,
) : HeldLock {
    private var held: PowerManager.WakeLock? = null

    override fun acquire() {
        held = locks.acquireWakeLock(LOCK_TAG, WAKE_LOCK_MS)
    }

    override fun release() {
        held?.let(locks::releaseWakeLock)
        held = null
    }

    private companion object {
        /** Far more than a search takes. In a session that is longer the watch may sleep, and the rest goes next time. */
        const val WAKE_LOCK_MS = 10 * 60_000L
    }
}

/** Without it Android 12 and older, and 13 before a later update, hear no answer to a search. */
internal class SearchMulticastLock(
    context: Context,
) : HeldLock {
    private val lock by lazy {
        context
            .getSystemService(WifiManager::class.java)
            .createMulticastLock(LOCK_TAG)
            .apply { setReferenceCounted(false) }
    }

    override fun acquire() = lock.acquire()

    override fun release() = lock.release()
}

private const val LOCK_TAG = "CrossTheFog:HandOff"

package codes.madera.crossfog.watch.link

import android.content.Context
import android.net.ConnectivityManager
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import codes.madera.crossfog.link.PhoneService
import codes.madera.crossfog.watch.core.service.transfer.runtime.TransferLockManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeNotNull
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** The hand-off's parts against the watch's real services. No assertion prints an address. */
class AndroidHandOffTest {
    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
    private val discovery = context.getSystemService(NsdManager::class.java)
    private val logged = CopyOnWriteArrayList<String>()

    private fun onWifi(test: (WifiNetwork) -> Unit) {
        val hold = WifiHold(context.getSystemService(ConnectivityManager::class.java), WIFI_MS) {}
        val request = AndroidWifiRequest(hold) { network -> NsdDiscovery(discovery, network) { logged += it } }
        try {
            val network = request.await()
            assumeNotNull("this device offers no Wi-Fi with an IPv4 address", network)
            test(network!!)
        } finally {
            request.release()
        }
    }

    @Test
    fun aSocketHasItsDescriptorBeforeItConnects() =
        onWifi { network ->
            network.newSocket().use { socket ->
                assertFalse(socket.isConnected)
                ParcelFileDescriptor.fromSocket(socket).use { assertTrue(it.fileDescriptor.valid()) }
            }
        }

    @Test
    fun aRunWaitsItsWholeLimitAndACancelEndsTheWait() =
        onWifi { network ->
            val run = network.discover()
            try {
                val began = SystemClock.elapsedRealtime()
                val found = run.next(2_000)
                assertTrue("too soon", found != null || SystemClock.elapsedRealtime() - began >= 2_000)
                run.cancel()
                assertTrue(run.next(60_000) == null)
                assertTrue("the wait went on", SystemClock.elapsedRealtime() - began < 30_000)
            } finally {
                run.stop()
            }
            assertEquals(emptyList<String>(), logged.toList())
        }

    /** The next run has to look the same service up again. */
    @Test
    fun whatIsAnnouncedOnTheNetworkIsFoundByOneRunAfterTheOther() =
        onWifi { network ->
            announced { name ->
                assumeTrue("Android itself does not find here what this device announces", isFoundByAndroid(name))
                for (run in listOf("the first run", "the second run")) assertTrue(run, network.finds(ANNOUNCED_PORT))
            }
        }

    private fun isFoundByAndroid(name: String): Boolean {
        val found = CountDownLatch(1)
        val listener =
            object : NsdManager.DiscoveryListener {
                override fun onDiscoveryStarted(serviceType: String) = Unit

                override fun onServiceFound(service: NsdServiceInfo) {
                    if (service.serviceName == name) found.countDown()
                }

                override fun onServiceLost(service: NsdServiceInfo) = Unit

                override fun onDiscoveryStopped(serviceType: String) = Unit

                override fun onStartDiscoveryFailed(
                    serviceType: String,
                    errorCode: Int,
                ) = Unit

                override fun onStopDiscoveryFailed(
                    serviceType: String,
                    errorCode: Int,
                ) = Unit
            }
        discovery.discoverServices(PhoneService.TYPE, NsdManager.PROTOCOL_DNS_SD, listener)
        try {
            return found.await(SEARCH_MS, TimeUnit.MILLISECONDS)
        } finally {
            // Android throws for a listener whose start failed.
            runCatching { discovery.stopServiceDiscovery(listener) }
        }
    }

    private fun WifiNetwork.finds(port: Int): Boolean {
        val run = discover()
        try {
            val end = SystemClock.elapsedRealtime() + SEARCH_MS
            while (SystemClock.elapsedRealtime() < end) if (run.next(1_000)?.port == port) return true
            return false
        } finally {
            run.stop()
        }
    }

    /** [test] is given the name that Android announces it by. */
    private fun announced(test: (String) -> Unit) {
        val answered = CountDownLatch(1)
        val listener =
            object : NsdManager.RegistrationListener {
                @Volatile var name: String? = null

                override fun onServiceRegistered(info: NsdServiceInfo) {
                    name = info.serviceName
                    answered.countDown()
                }

                override fun onRegistrationFailed(
                    info: NsdServiceInfo,
                    errorCode: Int,
                ) = answered.countDown()

                override fun onServiceUnregistered(info: NsdServiceInfo) = Unit

                override fun onUnregistrationFailed(
                    info: NsdServiceInfo,
                    errorCode: Int,
                ) = Unit
            }
        val service =
            NsdServiceInfo().apply {
                serviceName = PhoneService.NAME
                serviceType = PhoneService.TYPE
                port = ANNOUNCED_PORT
            }
        discovery.registerService(service, NsdManager.PROTOCOL_DNS_SD, listener)
        assertTrue("no answer", answered.await(SEARCH_MS, TimeUnit.MILLISECONDS))
        assumeNotNull("this device announces nothing", listener.name)
        try {
            test(listener.name!!)
        } finally {
            discovery.unregisterService(listener)
        }
    }

    /** A permission that is missing would throw here. */
    @Test
    fun bothLocksCanBeTakenAndGivenBackMoreThanOnce() {
        for (lock in listOf(AttemptWakeLock(TransferLockManager(context)), SearchMulticastLock(context))) {
            repeat(2) {
                lock.acquire()
                lock.release()
            }
        }
    }

    private companion object {
        const val WIFI_MS = 30_000
        const val SEARCH_MS = 30_000L

        // Not the phone's own, in case one is there.
        const val ANNOUNCED_PORT = 61_999
    }
}

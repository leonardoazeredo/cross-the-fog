package codes.madera.crossfog.watch.link

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeNotNull
import org.junit.Test
import java.net.ServerSocket
import java.util.concurrent.atomic.AtomicInteger

/** The request for Wi-Fi against the watch's real `ConnectivityManager`. No assertion prints an address. */
class WifiHoldTest {
    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
    private val manager = context.getSystemService(ConnectivityManager::class.java)
    private val losses = AtomicInteger()

    @Test
    fun itGivesTheWatchsOwnAddressOnWifiAndNothingAfterItsRelease() {
        val wifi = WifiHold(manager, LIMIT_MS) { losses.incrementAndGet() }
        try {
            val got = wifi.awaitNetwork()
            assumeNotNull("this device offers no Wi-Fi with an IPv4 address", got)
            val capabilities = manager.getNetworkCapabilities(got!!.network)
            assertTrue("not Wi-Fi", capabilities!!.hasTransport(NetworkCapabilities.TRANSPORT_WIFI))
            val listens = runCatching { ServerSocket(0, 1, got.address).close() }.isSuccess
            assertTrue("it is not an address of this watch", listens)
            assertEquals("a network that stays was told as lost", 0, losses.get())
        } finally {
            wifi.release()
            wifi.release()
        }
        assertTrue("it still gives what it gave back", wifi.await() == null)
        assertEquals(0, losses.get())
    }
}

private const val LIMIT_MS = 30_000

package codes.madera.crossfog.platform

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import java.io.File
import java.io.IOException
import javax.crypto.spec.SecretKeySpec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** What the process has one of, and the app's start that makes it. */
class ProcessLinkTest {
  @get:Rule val tmp: TemporaryFolder = TemporaryFolder()

  private val asked = mutableListOf<String>()
  private var refusesCallbacks = false

  /** An app that tells what it is asked for. All else that a context can do throws on this JVM. */
  private inner class App : Application() {
    override fun getApplicationContext(): Context = this.also { asked += "itself" }

    override fun registerActivityLifecycleCallbacks(callback: Application.ActivityLifecycleCallbacks?) {
      assertTrue(callback is OnStartedActivities)
      asked += "callbacks"
      if (refusesCallbacks) throw IllegalStateException("no callbacks")
    }

    override fun getNoBackupFilesDir(): File = tmp.root.also { asked += "a folder" }

    override fun getFilesDir(): File = tmp.root.also { asked += "a folder" }

    override fun getSystemService(name: String): Any? = null.also { asked += "a service" }
  }

  /**
   * It is the main thread, before the first activity. The Keystore would throw here, as this JVM has none, and a thread that
   * was started would be found by the tests that look for one.
   */
  @Test
  fun theStartOfTheAppCountsItsActivitiesAndTouchesNoFileNoKeystoreAndNoNetwork() {
    val broken = object : ContextWrapper(null) {
      override fun getApplicationContext(): Context = throw IllegalStateException("no app")
    }
    assertThrows("nothing is kept of a making that failed", IllegalStateException::class.java) { ProcessLink.of(broken) }
    val app = App()
    val start = { ListeningPackage().createApplicationLifecycleListeners(app).single().onCreate(app) }
    start()
    assertEquals(listOf("itself", "callbacks"), asked)
    // The app must start also then. Not in a test of its own, since the process makes its one link only once.
    refusesCallbacks = true
    start()
    assertEquals(listOf("itself", "callbacks", "callbacks"), asked)
    assertSame("the module's is the same one", ProcessLink.of(app), ProcessLink.of(broken))
  }

  @Test
  fun theAppStartsAlsoWhenThisDoesNot() {
    val logged = mutableListOf<String>()
    startGuarded(logged::add) { throw IllegalStateException("in /data/user/0") }
    startGuarded(logged::add) { throw NoClassDefFoundError("Landroid/net/nsd") }
    assertEquals(listOf("listening: IllegalStateException", "listening: NoClassDefFoundError"), logged)
    startGuarded({ throw IllegalStateException("no log") }) { throw IllegalStateException("in /data/user/0") }
  }

  @Test
  fun theStoresLookUpNothingBeforeTheirFirstUseAndTryAgainWhatFailed() {
    var fails = true
    val stores = LinkStores(
      noBackupDir = { tmp.root.also { asked += "a folder" } },
      sealKey = { dirs ->
        asked += dirs.map(File::getName).toString()
        if (fails) throw IOException("busy")
        SecretKeySpec(ByteArray(32) { 7 }, "AES")
      },
      stores = StagingStores(),
      syncDir = {},
    )
    assertEquals(emptyList<String>(), asked)
    assertThrows(IOException::class.java) { stores.staging }
    fails = false
    asked.clear()
    assertSame(stores.staging, stores.staging)
    stores.outbox
    assertEquals("one key for both", listOf("[staging, outbox]"), asked)
    assertEquals(File(tmp.root, "link"), stores.linkDir)
  }
}

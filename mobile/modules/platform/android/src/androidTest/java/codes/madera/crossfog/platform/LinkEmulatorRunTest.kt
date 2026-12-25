package codes.madera.crossfog.platform

import android.content.Context
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import codes.madera.crossfog.link.ActivityOffer
import codes.madera.crossfog.link.ActivitySink
import codes.madera.crossfog.link.ByteStream
import codes.madera.crossfog.link.Clock
import codes.madera.crossfog.link.CloseInfo
import codes.madera.crossfog.link.CloseReason
import codes.madera.crossfog.link.LinkConfig
import codes.madera.crossfog.link.LinkEvents
import codes.madera.crossfog.link.PhoneRouteStore
import codes.madera.crossfog.link.QrPayload
import codes.madera.crossfog.link.Revision
import codes.madera.crossfog.link.SecureSession
import codes.madera.crossfog.link.SessionDriver
import codes.madera.crossfog.link.Sessions
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.KeyStore
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The phone's half of a run between two emulators: it pairs with the watch, then has one normal session with a
 * route and a walk, over the real stores and a real Keystore identity. `link/emulator-run.sh` starts it beside the
 * watch's half and joins them; in any other run it is skipped, for want of a watch.
 *
 * What fails is said in fixed words and class names: an exception's own text can hold an address, and the QR text,
 * which holds the pairing code, comes in as a file so that it is in no command line or log.
 */
@RunWith(AndroidJUnit4::class)
class LinkEmulatorRunTest {
  private val args = InstrumentationRegistry.getArguments()
  private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
  private val dir = File(context.filesDir, "link-emulator-run")
  private val alias = "crossfog.link.test.emulator-run"
  private val clock = object : Clock {
    override fun nowMillis() = SystemClock.elapsedRealtime()
  }
  private val config = LinkConfig()

  @Test
  fun thePhonePairsThenCarriesARouteAndAWalk() {
    val mode = args.getString("linkEmulatorRun")
    assumeTrue("only link/emulator-run.sh runs this", mode != null)
    // The aliases and folders below are deleted, which must never be the app's own.
    check(context.packageName.endsWith(".test")) { "not the test package" }
    when (mode) {
      "check" -> assertNothingIsLeft()
      "clean" -> {
        clean()
        assertNothingIsLeft()
      }
      else -> {
        val failed = runCatching {
          clean()
          run()
        }.exceptionOrNull()
        val notCleaned = runCatching { clean() }.exceptionOrNull()
        // The run's own failure is the news; the script checks what is left either way.
        (failed ?: notCleaned)?.let { throw inFixedWords(it) }
      }
    }
  }

  private fun run() {
    check(dir.mkdirs()) { "no folder" }
    val key = Keys(context).stagingKey()
    val staging = StagingStore(File(dir, "staging"), key, StoreKind.STAGING, ::fsyncDirectory)
    val outbox = StagingStore(File(dir, "outbox"), key, StoreKind.OUTBOX, ::fsyncDirectory)
    val inKeystore = LinkIdentity(
      { KeystoreIdentity.exists(alias) },
      load = { KeystoreIdentity.load(alias) },
      make = { KeystoreIdentity.loadOrCreate(alias) },
      replace = { KeystoreIdentity.replace(alias) },
    )
    val thrown = CopyOnWriteArrayList<String>()
    val said = CopyOnWriteArrayList<Any?>()
    val phone = PhoneLink(staging, outbox, File(dir, "link"), ::fsyncDirectory, inKeystore, { thrown += it }, {}, {}) { name, payload ->
      if (name == "linkStatus") said += payload["paired"]
    }

    say("waiting-for-qr")
    val qr = readQr()
    val paired = CountDownLatch(1)
    var failure: PairFailureKind? = null
    phone.pairing.pair(qr) {
      failure = it
      paired.countDown()
    }
    assertTrue("pairing did not end", paired.await(WAIT_MS.toLong(), TimeUnit.MILLISECONDS))
    assertTrue("pairing: $failure $thrown", failure == null && thrown.isEmpty())
    assertEquals("what the page heard", listOf<Any?>(true), said.toList())
    assertTrue("the watch's key is not the one pinned", QrPayload.parse(qr)!!.watchHash.contentEquals(phone.pins.get()))
    val identity = KeystoreIdentity.load(alias)
    phone.routes.queue(
      ROUTE_ID,
      """{"routeId":"$ROUTE_ID","name":"Emulator run","createdAt":"2026-01-02T03:04:05Z","gpx":"${track("route")}"}""".toByteArray(),
    )
    val delivered = CountDownLatch(1)
    val stored = CountDownLatch(1)
    // Counted once the real store has returned, so nothing is still being written when this end closes.
    val routes = object : PhoneRouteStore by phone.routes {
      override fun markDelivered(routeId: String, revision: String) =
        phone.routes.markDelivered(routeId, revision).also { if (it) delivered.countDown() }
    }
    val sink = object : ActivitySink {
      override fun store(offer: ActivityOffer) = phone.sink.store(offer).also { stored.countDown() }
    }
    val socket = ServerSocket(args.getString("linkPhonePort")!!.toInt(), 1, InetAddress.getByName("127.0.0.1")).use { server ->
      server.soTimeout = WAIT_MS
      say("listening")
      server.accept()
    }
    val session = Link(socket) { raw, events ->
      Sessions.normalPhone(raw, identity, phone.pins, routes, sink, clock, config, Both(phone.events, events))
    }
    session.await(delivered, "the route was not confirmed")
    session.await(stored, "the walk was not stored")
    session.driver.close()
    assertEquals(CloseReason.LOCAL, session.end("the session"))

    assertTrue("the confirmed route is still queued", outbox.list().isEmpty())
    val walk = readStagedActivities(staging).readable.singleOrNull()
    assertTrue("the staged walk is not the one the watch sent", walk?.activityId == WALK_ID && Revision.of(walk.gpx) == Revision.of(track("walk")))
  }

  /** The script puts the QR text here from the watch's folder. It is deleted as soon as it was read. */
  private fun readQr(): String {
    val file = File(dir, "qr")
    val until = clock.nowMillis() + WAIT_MS
    while (!file.isFile) {
      assertTrue("no QR came", clock.nowMillis() < until)
      Thread.sleep(50)
    }
    val text = file.readText()
    file.delete()
    checkNotNull(QrPayload.parse(text)) { "not a QR of the link" }
    return text
  }

  /** Tells the script how far this half is. */
  private fun say(name: String) = check(File(dir, name).createNewFile()) { "cannot tell the script" }

  /** One session on [socket], from its start to the end of its driver. */
  private inner class Link(socket: Socket, make: (ByteStream, LinkEvents) -> SecureSession) : LinkEvents {
    private val ended = CountDownLatch(1)
    @Volatile private var reason: CloseReason? = null
    private val thrown = CopyOnWriteArrayList<String>()
    val driver = SessionDriver(
      socket.getInputStream(), socket.getOutputStream(), socket::shutdownOutput, socket::close,
      clock, config, log = { thrown += it }, onEnd = ended::countDown,
    ) { make(it, this) }

    init {
      driver.start()
    }

    override fun ready() = Unit

    override fun closed(reason: CloseReason, itemId: String?) {
      this.reason = reason
    }

    /** Waits for [latch], or fails at once when the session has ended without it. */
    fun await(latch: CountDownLatch, otherwise: String) {
      val until = clock.nowMillis() + WAIT_MS
      while (!latch.await(100, TimeUnit.MILLISECONDS)) {
        // The end may have come between the two looks.
        assertTrue("$otherwise; the session ended $reason $thrown", ended.count > 0 || latch.count == 0L)
        assertTrue("$otherwise in time", clock.nowMillis() < until)
      }
    }

    fun end(what: String): CloseReason? {
      assertTrue("$what did not end", ended.await(WAIT_MS.toLong(), TimeUnit.MILLISECONDS))
      assertTrue("$what: $thrown", thrown.isEmpty())
      return reason
    }
  }

  /** The app's own handling of an end, and this test's. */
  private class Both(private val app: LinkEvents, private val test: LinkEvents) : LinkEvents by app {
    override fun closedWith(info: CloseInfo) {
      app.closedWith(info)
      test.closedWith(info)
    }
  }

  private fun clean() {
    dir.deleteRecursively()
    KeystoreIdentity.delete(alias)
    // This package's own staging key; the tests that use it make it again.
    keyStore().let { if (it.containsAlias(Keys.STAGING_ALIAS)) it.deleteEntry(Keys.STAGING_ALIAS) }
  }

  private fun assertNothingIsLeft() {
    assertFalse("the folder is left", dir.exists())
    assertFalse("the identity is left", keyStore().containsAlias(alias))
    assertFalse("the staging key is left", keyStore().containsAlias(Keys.STAGING_ALIAS))
  }

  private fun keyStore() = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }

  private fun inFixedWords(thrown: Throwable): Throwable {
    if (thrown is AssertionError) return thrown
    val where = thrown.stackTrace.firstOrNull { it.className.startsWith(LinkEmulatorRunTest::class.java.name) }?.lineNumber
    return AssertionError("${thrown.javaClass.simpleName} at line $where")
  }

  private companion object {
    const val WAIT_MS = 60_000

    // Made up, and the same in the watch's half (its LinkEmulatorRunTest).
    const val ROUTE_ID = "11111111-1111-4111-8111-111111111471"
    const val WALK_ID = "22222222-2222-4222-8222-222222222471"

    /** A line of points in the sea off Null Island, long enough to take several TLS records. */
    fun track(name: String) = buildString {
      append("<gpx version='1.1'><trk><name>$name</name><trkseg>")
      for (i in 100..999) append("<trkpt lat='0.0$i' lon='0.0$i'><ele>1.0</ele></trkpt>")
      append("</trkseg></trk></gpx>")
    }
  }
}

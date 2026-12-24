package codes.madera.crossfog.link

import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Runs one [SecureSession] over the two streams of a connection (TCP and RFCOMM sockets both have
 * them), and is the only thing in `link/` with threads. Three of them, because a blocked read and a
 * blocked write must hold up neither each other nor a timeout:
 *
 * - the session thread makes the session and is the only one that ever calls it, so those calls need no
 *   lock; the stores and [LinkEvents] run on it too;
 * - the reader blocks in [input] and hands over one chunk at a time, so a slow store slows the peer down
 *   instead of filling the memory;
 * - the writer blocks in [output] and drains what the session wrote.
 *
 * What waits to be sent is at most twice [Framing.MAX_FRAME_BYTES], the record the writer is sending included,
 * as it is held until it has gone. That is room for the one item this end may have on its way and far more
 * confirmations than an honest peer earns; a peer that keeps sending and never reads would fill the memory with
 * them. A write past the limit throws, which ends the session with [CloseReason.WRITE_FAILED].
 *
 * They are daemon threads: a link never keeps a process alive. Nothing thrown on them reaches the
 * thread's end, because on Android that ends the process, and the watch's may be recording a walk. What a
 * call into the session throws ends the session with [CloseReason.CALL_FAILED].
 *
 * [LinkEvents.closedWith] is not the end: the last message may still be in the queue then. After it the
 * driver sends what is queued, says [endOutput], and reads and discards until the peer's end of stream,
 * since closing a TCP socket with unread input drops what was just sent; all of it within
 * [LinkConfig.closeTimeoutMs], and none of it after a send has failed. If the time runs out with something still
 * unsent, [log] gets a line, since the reason [closedWith][LinkEvents.closedWith] gave says nothing of it. Unsent
 * means not taken by the transport: a small last message to a peer that has vanished may be taken and lost with no
 * line. Then the driver closes the streams, waits for its threads and calls [onEnd], once, as the last thing the
 * last thread does, however the session and the wait ended. [onEnd] comes for every driver whose [start] returned,
 * also where [closedWith][LinkEvents.closedWith] does not (making the session threw, or an `Error` came out of
 * closing it).
 *
 * @param input its reads must have no timeout of their own (`Socket.soTimeout`): the throw would be taken for the
 *   end of the stream, and how long a peer may be silent is the [config]'s to say.
 * @param output must not buffer: what a write has taken counts as sent.
 * @param endOutput tells the peer that nothing more comes while input stays open (`Socket.shutdownOutput`).
 *   Each end waits for the other's end of stream before it closes, so over a transport that has no such
 *   call (`{}`) both wait out [LinkConfig.closeTimeoutMs] every time.
 * @param closeStreams closes both streams and makes a read or write blocked in them return, as closing a
 *   socket does. The end waits for that, so one that hangs, or throws without having closed them, holds back
 *   [onEnd], though never a caller of [close].
 * @param clock the one [makeSession] gives its session, whose deadlines are read against it.
 * @param config the one [makeSession] gives its session, or the two would keep different limits.
 * @param log gets a thread's role and the class of what was thrown, or a fixed line, nothing else. It is called
 *   on all three threads, at times on two at once.
 */
class SessionDriver(
  private val input: InputStream,
  private val output: OutputStream,
  private val endOutput: () -> Unit,
  private val closeStreams: () -> Unit,
  private val clock: Clock,
  private val config: LinkConfig,
  private val log: (String) -> Unit,
  private val onEnd: () -> Unit,
  private val makeSession: (ByteStream) -> SecureSession,
) {
  private enum class Event { BYTES, WAKE, DEADLINE, STREAM_ENDED, CLOSE }

  // Held for a look at the fields below and never across a call into the session, a stream or the app.
  private val lock = ReentrantLock()
  private val changed = lock.newCondition()

  private var closeAsked = false
  private var wakeAsked = false

  // Touched by the reader while arrived is 0 and by the session thread while it is not.
  private val chunk = ByteArray(CHUNK_BYTES)
  private var arrived = 0
  private var readingSince = 0L
  private var readerDone = false

  private val queue = ArrayDeque<ByteArray>()
  private var queuedBytes = 0L

  /** Lower only in a test, before [start]. */
  internal var queueLimitBytes = 2L * Framing.MAX_FRAME_BYTES
  private var ending = false
  private var sendFailedAt: Long? = null
  private var writerDone = false

  // The session will not be called again. Not the same as ending, which is set inside a call that may still be using the chunk.
  private var over = false

  // Only the session thread uses it.
  private var streaming = false

  @Volatile private var streamsClosing = false

  private val sessionThread = thread("session", ::run)
  private val reader = thread("reader", ::read)
  private val writer = thread("writer", ::write)

  private val outgoing = object : ByteStream {
    // Kept without a copy: TLS hands over a new array for each record.
    override fun write(bytes: ByteArray) = lock.withLock {
      if (ending || sendFailedAt != null) throw IOException("stream closed")
      if (queuedBytes + bytes.size > queueLimitBytes) throw IOException("the send queue is full")
      queue.addLast(bytes)
      queuedBytes += bytes.size
      changed.signalAll()
    }

    // Called from inside a session call, so it waits for nothing.
    override fun close() = lock.withLock {
      ending = true
      changed.signalAll()
    }
  }

  /**
   * Starts the session; once only. If the first call throws, nothing runs and the streams are still the caller's to
   * close; a second one throws while the session runs on.
   */
  fun start() = sessionThread.start()

  /**
   * An item was queued. From any thread, also from inside a store or [LinkEvents]; returns at once. Does nothing once the session is over: the next one finds the item queued.
   * A store must not call it when a look at its queue found nothing: each wake is another look, so such a session would never be idle and never reach [LinkConfig.silenceTimeoutMs].
   */
  fun wake() = lock.withLock {
    wakeAsked = true
    changed.signalAll()
  }

  /** Ends the session with [CloseReason.LOCAL] after the call it is in, if any. From any thread, also from inside a store or [LinkEvents]; returns at once. */
  fun close() = lock.withLock {
    closeAsked = true
    changed.signalAll()
  }

  private fun run() {
    guarded("session") { runSession() }
    guarded("session") { if (!finishStreams()) say { "link session: ended with something unsent" } }
    streamsClosing = true
    guarded("session") { closeStreams() }
    joinFully(reader)
    joinFully(writer)
    onEnd()
  }

  private fun runSession() {
    val session = makeSession(outgoing)
    try {
      reader.start()
      writer.start()
      streaming = true
      lock.withLock { readingSince = clock.nowMillis() }
      session.open()
      while (!lock.withLock { ending }) step(session)
    } catch (t: Throwable) {
      note("session", t)
      // Does nothing if the session was already over, so closedWith is not heard twice.
      session.closeWith(CloseReason.CALL_FAILED)
    }
  }

  private fun step(session: SecureSession) {
    when (nextEvent(session.nextDeadline())) {
      Event.BYTES -> {
        session.onBytes(chunk, 0, arrived)
        lock.withLock {
          arrived = 0
          // The peer is not silent while this end is too busy to read.
          readingSince = clock.nowMillis()
          changed.signalAll()
        }
      }
      Event.WAKE -> session.wake()
      Event.DEADLINE -> Unit
      Event.STREAM_ENDED -> session.onTransportClosed()
      Event.CLOSE -> session.close()
    }
    // After every event, so that neither a steady stream of bytes nor of wakes can hold off a deadline of the session's own.
    // The silence limit is not one of them: it is looked at only when no wake is waiting.
    val deadline = session.nextDeadline() ?: return
    if (clock.nowMillis() >= deadline) session.tick()
  }

  /** Waits for what the session must hear next. [deadline] cannot move meanwhile: only the waiting thread calls the session. */
  private fun nextEvent(deadline: Long?): Event {
    lock.lock()
    try {
      while (true) {
        if (closeAsked) return Event.CLOSE
        val now = clock.nowMillis()
        val failedAt = sendFailedAt
        // A peer that never stops sending must not keep a session that can no longer answer.
        if (failedAt != null && now >= failedAt + config.closeTimeoutMs) return Event.STREAM_ENDED
        if (arrived > 0) return Event.BYTES
        if (readerDone) return Event.STREAM_ENDED
        if (wakeAsked) {
          wakeAsked = false
          return Event.WAKE
        }
        // A read that stays blocked is how this end knows it has taken all that had arrived.
        val drainedAt = failedAt?.let { maxOf(it, readingSince) + DRAINED_AFTER_MS }
        if (drainedAt != null && now >= drainedAt) return Event.STREAM_ENDED
        if (deadline != null && now >= deadline) return Event.DEADLINE
        // With no wait of its own running, nothing else would ever end a session whose peer has vanished.
        val silentAt = if (deadline == null) readingSince + config.silenceTimeoutMs else null
        if (silentAt != null && now >= silentAt) return Event.CLOSE
        await(listOfNotNull(deadline, silentAt, drainedAt).min() - now)
      }
    } finally {
      lock.unlock()
    }
  }

  /** Gives the last messages their way out; false when the time for it ran out first. After a failed send there is none, so there is nothing to wait for. */
  private fun finishStreams(): Boolean = lock.withLock {
    ending = true
    over = true
    changed.signalAll()
    val until = clock.nowMillis() + config.closeTimeoutMs
    while (streaming && sendFailedAt == null && !(readerDone && writerDone)) {
      val left = until - clock.nowMillis()
      if (left <= 0) return queuedBytes == 0L
      await(left)
    }
    true
  }

  private fun read() {
    try {
      while (true) {
        val n = input.read(chunk)
        if (n < 0) break
        lock.withLock {
          if (!over) arrived = n
          changed.signalAll()
          while (arrived > 0 && !over) await()
        }
      }
    } catch (t: Throwable) {
      noteCut("reader", t)
    } finally {
      lock.withLock {
        readerDone = true
        changed.signalAll()
      }
    }
  }

  private fun write() {
    try {
      while (true) {
        val bytes = nextToSend() ?: break
        output.write(bytes)
        val sentAll = lock.withLock {
          queuedBytes -= bytes.size
          queue.isEmpty()
        }
        if (sentAll) output.flush()
      }
      try {
        endOutput()
      } catch (t: Throwable) {
        // Everything is sent by now, so this must not count as a failed send and cut the wait for the peer short.
        noteCut("writer", t)
      }
    } catch (t: Throwable) {
      noteCut("writer", t)
      lock.withLock {
        sendFailedAt = clock.nowMillis()
        queue.clear()
      }
    } finally {
      lock.withLock {
        writerDone = true
        changed.signalAll()
      }
    }
  }

  private fun nextToSend(): ByteArray? = lock.withLock {
    while (queue.isEmpty() && !ending) await()
    queue.removeFirstOrNull()
  }

  /** Waits for a change, at most [ms]. Whoever waits looks again, so an interrupt (left behind by a store, say) is only one more look. */
  private fun await(ms: Long = Long.MAX_VALUE) {
    try {
      changed.await(ms, TimeUnit.MILLISECONDS)
    } catch (e: InterruptedException) {
      // the caller's loop decides
    }
  }

  private fun joinFully(thread: Thread) {
    while (true) {
      try {
        return thread.join()
      } catch (e: InterruptedException) {
        // the end is given only once the thread is done
      }
    }
  }

  private fun thread(role: String, body: () -> Unit) = Thread({ guarded(role, body) }, "link-$role").apply { isDaemon = true }

  /**
   * Notes what ended a read, a write or [endOutput], unless it was this driver's own close, which is how they end and not news.
   * Called before the other threads can see the end, as the session thread may close the streams as soon as it does.
   */
  private fun noteCut(role: String, t: Throwable) {
    if (!streamsClosing) note(role, t)
  }

  private inline fun guarded(role: String, call: () -> Unit) {
    try {
      call()
    } catch (t: Throwable) {
      note(role, t)
    }
  }

  private fun note(role: String, t: Throwable) = say { "link $role: ${t.javaClass.simpleName}" }

  /** Never throws, whatever [line] or [log] does: what the caller does next (close the session, tell the others) matters more than a line. */
  private inline fun say(line: () -> String) {
    try {
      log(line())
    } catch (e: Throwable) {
      // memory may be what ran out, and then making the line can throw too
    }
  }

  private companion object {
    // About one TLS record: TlsSession copies what is left of a chunk for every record in it.
    const val CHUNK_BYTES = 16 * 1024

    // Far longer than a reader needs to come back from a read that has bytes, on a busy watch too.
    const val DRAINED_AFTER_MS = 1_000L
  }
}

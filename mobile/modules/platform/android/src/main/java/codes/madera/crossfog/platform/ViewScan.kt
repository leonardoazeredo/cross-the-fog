package codes.madera.crossfog.platform

/**
 * The scans of one camera view: another [ScanSession] for each time the view is attached, since a stopped one stays
 * stopped. The navigator can take a view off the window and put it back while another screen closes. None begins once the
 * view has told a code or a failure or was destroyed: the screen mounts another view then. For the main thread.
 *
 * @param begin binds the camera for a new session.
 */
internal class ViewScan(private val newSession: () -> ScanSession, private val begin: (ScanSession) -> Unit) {
  private var session: ScanSession? = null
  private var isOver = false

  fun attached() {
    if (isOver || session != null) return
    val next = newSession()
    session = next
    next.step { begin(next) }
  }

  fun detached() {
    val last = session ?: return
    session = null
    last.stop()
    isOver = isOver || last.hasTold
  }

  fun destroyed() {
    isOver = true
    detached()
  }
}

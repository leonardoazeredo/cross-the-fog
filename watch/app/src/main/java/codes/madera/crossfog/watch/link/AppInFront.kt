package codes.madera.crossfog.watch.link

/**
 * What the hand-off is told of the app: that it is in front, and whether a walk may be being recorded. For the main
 * thread, except [mayBeRecording].
 *
 * @param onOpened also when the user looks again, and when the recorder has read its draft.
 */
internal class AppInFront(
    private val onOpened: () -> Unit,
    private val onLeft: () -> Unit,
) {
    /** Two for a moment when one activity takes the place of another: the old one stops only after the new one is there. */
    private val started = mutableSetOf<Any>()

    /** Null until the recorder has read its draft. */
    @Volatile private var isRecording: (() -> Boolean)? = null

    /** From any thread. As long as nobody knows, a walk may go on that a restart has interrupted, so it counts as one. */
    fun mayBeRecording(): Boolean = isRecording?.invoke() ?: true

    /**
     * The recorder has read what it kept of a walk, if any. The openings before that led to nothing, so this is one more;
     * the hand-off asks [mayBeRecording] itself.
     */
    fun draftRead(isRecording: () -> Boolean) {
        this.isRecording = isRecording
        if (started.isNotEmpty()) onOpened()
    }

    fun resumed(activity: Any) {
        started += activity
        onOpened()
    }

    /** With the always-on display an activity stays resumed while the watch is dimmed. One that has stopped is not seen. */
    fun lookedAtAgain(activity: Any) {
        if (activity in started) onOpened()
    }

    fun stopped(
        activity: Any,
        changingConfigurations: Boolean,
    ) {
        started -= activity
        if (started.isEmpty() && !changingConfigurations) onLeft()
    }
}

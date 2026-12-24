package codes.madera.crossfog.watch.link

/** What the pairing screen shows. */
internal sealed interface PairingState {
    data object Idle : PairingState

    data object Starting : PairingState

    /** [code] can be scanned; [notice] is about the last connection that got as far as a hello. */
    data class Showing(
        val code: PairingCode,
        val notice: PairingNotice? = null,
    ) : PairingState

    data object Pairing : PairingState

    /** The attempt is over, and only a new one shows another code. */
    sealed interface Ended : PairingState

    /** This watch holds the phone's key. The phone may not hold the watch's: the last message can have been lost. */
    data object Paired : Ended

    data object TooManyTries : Ended

    data object Expired : Ended

    data object NoWifi : Ended

    /**
     * A pin is stored, and this watch's key did not load or sign, or the Keystore did not even say whether it is there.
     * That can pass, so the pairing may be given up only when the attempt right before this one ended so too, which is
     * [again].
     */
    data class KeyUnusable(
        val again: Boolean,
    ) : Ended

    data object Failed : Ended
}

internal enum class PairingNotice { WRONG_CODE, CONNECTION_LOST }

/**
 * The QR's text. It holds the one-time code, so no `toString` has it: a state gets into logs and failed assertions.
 */
internal class PairingCode(
    val text: String,
) {
    override fun toString() = "PairingCode"
}

package codes.madera.crossfog.watch.link

import androidx.activity.ComponentActivity
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import codes.madera.crossfog.watch.presentation.navigation.WatchRoutes

/**
 * Opens [pairing] while its screen is the one shown and leaves it otherwise. It belongs above whatever ambient takes
 * off the screen, as the code has to outlast that, and gives nothing up when it is disposed: the next activity goes on
 * with the same code.
 *
 * @param route the current one, null while it is not known.
 */
@Composable
internal fun PairingEffect(
    activity: ComponentActivity,
    route: String?,
    pairing: WatchPairing,
) {
    DisposableEffect(activity, route, pairing) {
        val observer =
            LifecycleEventObserver { _, event ->
                pairing.follow(route, event, activity.isChangingConfigurations, activity.isFinishing)
            }
        // It is told at once of every event up to where the activity is now.
        activity.lifecycle.addObserver(observer)
        onDispose { activity.lifecycle.removeObserver(observer) }
    }
}

/** What an [event] of the activity means for the pairing while [route] is shown. */
internal fun WatchPairing.follow(
    route: String?,
    event: Lifecycle.Event,
    changingConfigurations: Boolean,
    finishing: Boolean,
) {
    when {
        event == Lifecycle.Event.ON_DESTROY -> if (finishing) leave()
        // Nothing here may rely on a timer once the app is off the screen, as Android can freeze it with Wi-Fi and the
        // port still open.
        event == Lifecycle.Event.ON_STOP -> if (!changingConfigurations) leaveUnlessEnded()
        route == WatchRoutes.LINK_PAIRING -> if (event == Lifecycle.Event.ON_START) open()
        route != null -> leave()
    }
}

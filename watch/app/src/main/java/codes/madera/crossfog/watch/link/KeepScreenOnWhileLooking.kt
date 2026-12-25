package codes.madera.crossfog.watch.link

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.platform.LocalView
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow

/**
 * Keeps the screen on while the watch looks for the phone, as it does so only with the app in front, and for no longer
 * than [LOOKING_SCREEN_MS] each time: another number is another look. It belongs above whatever ambient takes off the
 * screen.
 *
 * On the root view and not with `KeepScreenOnEffect`, which gives back what it found: the pairing screen uses that one
 * and can still be there when this begins. The look would then find the screen kept on, and leave it on for good when it
 * ends after the pairing screen.
 */
@Composable
internal fun KeepScreenOnWhileLooking(
    looks: StateFlow<Int?>,
    isAmbient: Boolean,
) {
    val look by looks.collectAsState()
    val isInTime by produceState(initialValue = false, look) {
        value = look != null
        delay(LOOKING_SCREEN_MS)
        value = false
    }
    val root = LocalView.current.rootView
    val keepsOn = isInTime && !isAmbient
    DisposableEffect(root, keepsOn) {
        root.keepScreenOn = keepsOn
        onDispose { root.keepScreenOn = false }
    }
}

internal const val LOOKING_SCREEN_MS = 30_000L

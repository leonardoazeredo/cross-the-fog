package codes.madera.crossfog.watch.link

import android.util.Log
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.Text
import codes.madera.crossfog.watch.GlanceMapWearApp
import codes.madera.crossfog.watch.R
import codes.madera.crossfog.watch.presentation.features.settings.SettingsSectionChip
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** What the Link row reads. [status] is null when the link does not build. */
internal data class LinkRowValues(
    val status: WatchLinkStatus?,
    val waitingWalks: WaitingWalks,
)

/** The count does not depend on the link: one that does not build is why a walk waits. */
internal fun readLinkRow(
    status: () -> WatchLinkStatus,
    waitingWalks: () -> WaitingWalks,
    log: (errorClass: String) -> Unit = { Log.w("WatchLink", "the link did not open: $it") },
): LinkRowValues =
    LinkRowValues(
        status = runCatching(status).onFailure { log(it.javaClass.simpleName) }.getOrNull(),
        waitingWalks = waitingWalks(),
    )

/** The Link row in settings: says what is stored, and opens the pairing. */
@Composable
internal fun LinkSettingsRow(onOpenPairing: () -> Unit) {
    val container = (LocalContext.current.applicationContext as GlanceMapWearApp).container
    val attemptsOver by container.watchPairing.attemptsOver.collectAsState()
    LinkSettingsRow(attemptsOver, onOpenPairing) {
        readLinkRow(
            status = { container.watchLink.status() },
            waitingWalks = { container.unqueuedWalks.waiting { container.watchLink.outbox } },
        )
    }
}

/**
 * [read] is called off the main thread, and again whenever the user comes back or [attemptsOver] changes: a pairing that
 * was left can still store or clear a pin while this is on the screen.
 */
@Composable
internal fun LinkSettingsRow(
    attemptsOver: Int,
    onOpenPairing: () -> Unit,
    read: () -> LinkRowValues,
) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var values by remember { mutableStateOf<LinkRowValues?>(null) }
    LaunchedEffect(lifecycle, attemptsOver) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            values = withContext(Dispatchers.IO) { read() }
        }
    }
    values?.let { LinkSettingsContent(it, onOpenPairing) }
}

@Composable
internal fun LinkSettingsContent(
    values: LinkRowValues,
    onOpenPairing: () -> Unit,
) {
    val status = values.status
    val waiting = values.waitingWalks.shown()
    if (status == null && waiting == null) return
    Column {
        if (status == null) {
            // A link that does not build cannot pair.
            Text(stringResource(R.string.settings_link), style = MaterialTheme.typography.titleMedium)
        } else {
            SettingsSectionChip(
                label = stringResource(R.string.settings_link),
                secondaryLabel =
                    if (status.paired) stringResource(R.string.settings_link_paired) else stringResource(R.string.settings_link_not_paired),
                onClick = onOpenPairing,
            )
            if (status.asideWalks > 0) {
                Text(stringResource(R.string.settings_link_walks_not_sent, status.asideWalks), style = MaterialTheme.typography.bodySmall)
            }
        }
        if (waiting != null) {
            Text(stringResource(R.string.settings_link_walks_not_ready, waiting), style = MaterialTheme.typography.bodySmall)
        }
    }
}

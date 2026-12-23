package codes.madera.crossfog.watch.link

import android.util.Log
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.Text
import codes.madera.crossfog.watch.GlanceMapWearApp
import codes.madera.crossfog.watch.R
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

/** The Link row in settings: only says what is stored. It has no control, because nothing here can pair yet. */
@Composable
internal fun LinkSettingsRow() {
    val context = LocalContext.current
    var values by remember { mutableStateOf<LinkRowValues?>(null) }
    LaunchedEffect(Unit) {
        values =
            withContext(Dispatchers.IO) {
                val container = (context.applicationContext as GlanceMapWearApp).container
                readLinkRow(
                    status = { container.watchLink.status() },
                    waitingWalks = { container.unqueuedWalks.waiting { container.watchLink.outbox } },
                )
            }
    }
    values?.let { LinkSettingsContent(it) }
}

@Composable
internal fun LinkSettingsContent(values: LinkRowValues) {
    val status = values.status
    val waiting = values.waitingWalks.shown()
    if (status == null && waiting == null) return
    Column {
        Text(stringResource(R.string.settings_link), style = MaterialTheme.typography.titleMedium)
        if (status != null) {
            Text(
                if (status.paired) stringResource(R.string.settings_link_paired) else stringResource(R.string.settings_link_not_paired),
                style = MaterialTheme.typography.bodySmall,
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

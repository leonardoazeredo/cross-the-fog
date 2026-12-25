package codes.madera.crossfog.watch.link

import androidx.annotation.StringRes
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Paint
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.sp
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.Text
import codes.madera.crossfog.watch.R
import codes.madera.crossfog.watch.presentation.ui.KeepScreenOnEffect
import codes.madera.crossfog.watch.presentation.ui.WearActionButtonRole
import codes.madera.crossfog.watch.presentation.ui.WearActionDialogButton
import codes.madera.crossfog.watch.presentation.ui.WearActionScreen
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.filter

/** Shows how the pairing goes. It neither opens nor leaves it: see [PairingEffect]. */
@Composable
internal fun PairingScreen(
    pairing: WatchPairing,
    onDone: () -> Unit,
) {
    // It comes back to Idle only when it is left, and a screen on its way out must not look as if it began again.
    val states = remember(pairing) { pairing.state.filter { it != PairingState.Idle } }
    val state by states.collectAsState(pairing.state.value)
    PairingContent(state, onDone, pairing::again, pairing::startOver)
}

@Composable
internal fun PairingContent(
    state: PairingState,
    onDone: () -> Unit,
    onAgain: () -> Unit,
    onStartOver: () -> Unit,
) {
    if (state != PairingState.Idle && state !is PairingState.Ended) KeepScreenOnEffect()
    when (state) {
        PairingState.Idle, PairingState.Starting -> Waiting(R.string.pairing_connecting)
        is PairingState.Showing -> PairingQr(state)
        PairingState.Pairing -> Waiting(R.string.pairing_running)
        PairingState.Paired -> Ended(R.string.pairing_paired, R.string.common_done, onDone)
        PairingState.TooManyTries -> Ended(R.string.pairing_too_many_tries, R.string.pairing_new_qr, onAgain)
        PairingState.Expired -> Ended(R.string.pairing_expired, R.string.pairing_new_qr, onAgain)
        PairingState.NoWifi -> Ended(R.string.pairing_no_wifi, R.string.common_retry, onAgain)
        PairingState.Failed -> Ended(R.string.pairing_failed, R.string.pairing_new_qr, onAgain)
        is PairingState.KeyUnusable ->
            when {
                state.again -> StartOver(onStartOver)
                else -> Ended(R.string.pairing_failed, R.string.pairing_new_qr, onAgain)
            }
    }
}

@Composable
private fun Waiting(
    @StringRes text: Int,
) {
    Box(Modifier.fillMaxSize().background(Color.Black), contentAlignment = Alignment.Center) {
        Text(stringResource(text), Modifier.fillMaxWidth(0.8f), textAlign = TextAlign.Center)
    }
}

@Composable
private fun Ended(
    @StringRes text: Int,
    @StringRes button: Int,
    onClick: () -> Unit,
) = Ended(text, WearActionDialogButton(stringResource(button), onClick))

/** It scrolls, so that a long text cannot push a button off the screen. */
@Composable
private fun Ended(
    @StringRes text: Int,
    vararg buttons: WearActionDialogButton,
) = WearActionScreen(title = stringResource(text), buttons = buttons.toList()) {}

/** Asks before it removes a pairing: the key may only have failed for a while. */
@Composable
private fun StartOver(onStartOver: () -> Unit) {
    var asks by remember { mutableStateOf(false) }
    if (asks) {
        RemoveQuestion(onStartOver) { asks = false }
    } else {
        Ended(R.string.pairing_key_unusable, R.string.pairing_start_over) { asks = true }
    }
}

@Composable
private fun RemoveQuestion(
    onRemove: () -> Unit,
    onCancel: () -> Unit,
) {
    var canRemove by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        delay(REMOVE_WAITS_MS)
        canRemove = true
    }
    Ended(
        R.string.pairing_remove_question,
        WearActionDialogButton(
            stringResource(R.string.pairing_remove),
            onRemove,
            enabled = canRemove,
            role = WearActionButtonRole.Destructive,
        ),
        WearActionDialogButton(
            stringResource(R.string.common_cancel),
            onCancel,
            role = WearActionButtonRole.Secondary,
        ),
    )
}

/**
 * "Remove" comes up under the finger that tapped "Start over". Android's double tap is over after 300 ms, so a second
 * tap that was still meant for the first button does not reach this one.
 */
private const val REMOVE_WAITS_MS = 500L

/** Black on white in any theme, as a scanner wants it, with a line above the code and, with a notice, one below. */
@Composable
private fun PairingQr(state: PairingState.Showing) {
    val grid = remember(state.code) { QrGrid.of(state.code.text) }
    val description = stringResource(R.string.pairing_qr_description)
    BoxWithConstraints(Modifier.fillMaxSize().background(Color.White)) {
        val place = QrPlace(constraints.maxWidth, constraints.maxHeight, grid.size)
        val density = LocalDensity.current
        val side = with(density) { (grid.size * place.module).toDp() }
        val lineRoom = with(density) { place.borderTop.toDp() }
        Canvas(
            Modifier
                .offset { IntOffset(place.left, place.top) }
                .size(side)
                // Nothing of the code itself: it can be read by any accessibility service.
                .semantics { contentDescription = description },
        ) { drawSquares(grid, place.module) }
        val (above, below) =
            when (state.notice) {
                null -> R.string.pairing_scan_with_phone to null
                PairingNotice.WRONG_CODE -> R.string.pairing_wrong_code to R.string.pairing_scan_again
                PairingNotice.CONNECTION_LOST -> R.string.pairing_connection_lost to R.string.pairing_scan_again
            }
        Box(Modifier.align(Alignment.TopCenter).height(lineRoom), Alignment.BottomCenter) { Line(above) }
        if (below != null) {
            Box(Modifier.align(Alignment.BottomCenter).height(lineRoom), Alignment.TopCenter) { Line(below) }
        }
    }
}

private fun DrawScope.drawSquares(
    grid: QrGrid,
    module: Int,
) = drawIntoCanvas { canvas ->
    val paint =
        Paint().apply {
            color = Color.Black
            isAntiAlias = false
        }
    for (y in 0 until grid.size) {
        for (x in 0 until grid.size) {
            if (!grid.isBlack(x, y)) continue
            val left = (x * module).toFloat()
            val top = (y * module).toFloat()
            canvas.drawRect(left, top, left + module, top + module, paint)
        }
    }
}

/** The same size at every font size of the system: a larger one leaves the circle, a smaller one is hard to read. */
@Composable
private fun Line(
    @StringRes text: Int,
) {
    CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, fontScale = 1f)) {
        Text(
            stringResource(text),
            color = Color.Black,
            style = MaterialTheme.typography.bodySmall.copy(fontSize = 12.sp, lineHeight = 14.sp),
            maxLines = 1,
            softWrap = false,
            overflow = TextOverflow.Visible,
        )
    }
}

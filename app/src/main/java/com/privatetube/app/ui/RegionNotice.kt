package com.privatetube.app.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.onFocusChanged
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Text
import com.privatetube.app.R

/**
 * Tells the viewer that the site is sending its safe-for-work edition to this region. Shown once; it comes back only
 * if the usual site has been seen in between.
 */
@Composable
fun RegionNotice(safeForWork: Boolean) {
    var dismissed by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(safeForWork) { if (!safeForWork) dismissed = false }
    // Not over an empty screen: the list comes first, its pictures get a moment, then the notice.
    var ready by remember { mutableStateOf(false) }
    LaunchedEffect(safeForWork) {
        ready = false
        if (!safeForWork) return@LaunchedEffect
        // Should no list ever appear, the notice is still shown.
        withTimeoutOrNull(MAX_WAIT_MS) { snapshotFlow { ContentShown.value }.first { it } }
        delay(PICTURES_MS)
        ready = true
    }
    if (!safeForWork || dismissed || !ready) return
    MenuDialog(onDismiss = { dismissed = true }) {
        val button = remember { FocusRequester() }
        // The window of the dialog gets the focus a moment after it appears: the request is repeated until the
        // button really has it, so that one press of OK closes the notice.
        var focused by remember { mutableStateOf(false) }
        LaunchedEffect(Unit) {
            repeat(30) {
                if (focused) return@LaunchedEffect
                runCatching { button.requestFocus() }
                delay(100)
            }
        }
        Text(
            stringResource(R.string.safe_region_message),
            fontSize = 22.sp, lineHeight = 30.sp, color = AppColors.TextPrimary, textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth(),
        )
        Box(Modifier.fillMaxWidth().onFocusChanged { focused = it.hasFocus }, contentAlignment = Alignment.Center) {
            ActionButton(stringResource(R.string.safe_region_ok), { dismissed = true }, focusRequester = button)
        }
    }
}

/** Set once a grid has put a list on the screen. */
object ContentShown {
    var value by mutableStateOf(false)
}

private const val MAX_WAIT_MS = 15_000L
private const val PICTURES_MS = 2_000L

package dev.tippi.mobile.web

import android.view.ViewGroup
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.res.colorResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import dev.tippi.mobile.R
import dev.tippi.mobile.WordButton
import dev.tippi.mobile.Words
import dev.tippi.mobile.machines.Machine
import dev.tippi.mobile.machines.shownName

/** A machine's web UI on screen, or why there is none yet. */
@Composable
fun MachinePageView(page: MachinePage, machine: Machine, onMachines: () -> Unit) {
    // The page keeps clear of the edges itself, if it can. The keyboard always makes the view smaller.
    val isWhole = page.state == MachinePage.State.Open && page.knowsEdges
    Box(
        Modifier.fillMaxSize().background(colorResource(R.color.panel))
            .then(if (isWhole) Modifier.imePadding() else Modifier.safeDrawingPadding()),
        contentAlignment = Alignment.Center,
    ) {
        when (page.state) {
            MachinePage.State.Open -> {
                WebViewHost(page)
                if (!page.hasDrawn) Opening(machine, onMachines)
            }
            MachinePage.State.Opening -> Opening(machine, onMachines)
            MachinePage.State.Unreachable -> Problem(
                stringResource(R.string.page_unreachable, machine.shownName),
                stringResource(R.string.page_unreachable_detail),
            ) {
                WordButton(stringResource(R.string.page_try_again)) { page.retry() }
                WordButton(stringResource(R.string.machines_shortcut), onClick = onMachines)
            }
            MachinePage.State.Unanswered -> Problem(
                stringResource(R.string.page_unanswered, machine.shownName),
                stringResource(R.string.page_unanswered_detail),
            ) {
                WordButton(stringResource(R.string.page_try_again)) { page.retry() }
                WordButton(stringResource(R.string.machines_shortcut), onClick = onMachines)
            }
            MachinePage.State.NeedsWebView -> Problem(
                stringResource(R.string.page_needs_web_view),
                stringResource(R.string.page_needs_web_view_detail),
            ) { WordButton(stringResource(R.string.machines_shortcut), onClick = onMachines) }
        }
    }
}

@Composable
private fun Opening(machine: Machine, onMachines: () -> Unit) = Column(
    // Taking pointer input keeps taps from the page behind it.
    Modifier.fillMaxSize().background(colorResource(R.color.panel)).pointerInput(Unit) {},
    horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center,
) {
    Words(stringResource(R.string.page_opening, machine.shownName), size = 14.5.sp)
    WordButton(stringResource(R.string.machines_shortcut), onClick = onMachines)
}

@Composable
private fun WebViewHost(page: MachinePage) {
    val view = page.view ?: return
    BackHandler(enabled = page.canGoBack) { view.goBack() }
    key(view) {
        AndroidView(
            factory = {
                // It is still in the last host if the list of machines was on screen in the meantime.
                (view.parent as? ViewGroup)?.removeView(view)
                view
            },
            Modifier.fillMaxSize())
    }
}

@Composable
private fun Problem(title: String, detail: String, buttons: @Composable () -> Unit) = Column(
    Modifier.padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally,
    verticalArrangement = Arrangement.spacedBy(8.dp),
) {
    Words(
        title, Modifier.semantics { heading() }, 18.sp, R.color.strong, FontWeight.SemiBold, TextAlign.Center)
    Words(detail, size = 14.5.sp, align = TextAlign.Center)
    buttons()
}

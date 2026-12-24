package dev.tippi.mobile

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts.RequestPermission
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.colorResource
import androidx.core.content.edit
import androidx.lifecycle.compose.LifecycleStartEffect
import dev.tippi.mobile.files.FileScreen
import dev.tippi.mobile.files.PickedFiles
import dev.tippi.mobile.files.SharedInbox
import dev.tippi.mobile.machines.MachinesView
import dev.tippi.mobile.machines.Phone
import dev.tippi.mobile.pairing.PairingQuestion
import dev.tippi.mobile.pairing.PairingView
import dev.tippi.mobile.push.Notices
import dev.tippi.mobile.web.MachinePage
import dev.tippi.mobile.web.MachinePageView
import dev.tippi.mobile.web.WebStorage
import kotlinx.coroutines.launch

/** What is open on top of the web UI. */
private enum class Sheet { Machines, Pairing }

/**
 * Pairing until there is a machine, then the web UI of one of them. [wantsMachines] asks for the list of
 * them, once.
 */
@Composable
fun RootView(
    phone: Phone, notices: Notices, screen: FileScreen, picked: PickedFiles, inbox: SharedInbox,
    wantsMachines: Boolean,
    oldestWebView: Int = MachinePage.OLDEST_WEB_VIEW, onMachinesShown: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val storage = remember { WebStorage(context.filesDir.resolve("web"), context) }
    val settings = remember { context.getSharedPreferences("settings", Context.MODE_PRIVATE) }
    var sheet by rememberSaveable { mutableStateOf<Sheet?>(null) }
    var page by remember { mutableStateOf<MachinePage?>(null) }

    /** Until the app is on screen, the phone connects to nothing. */
    var hasAppeared by remember { mutableStateOf(false) }

    /** The machine whose web UI was open last. */
    var chosen by remember { mutableStateOf(settings.getString("machine", null)) }
    val pairing = phone.pairing
    val machines = phone.machines.all
    val current = machines.find { it.id.text == chosen } ?: machines.firstOrNull()

    fun choose(machine: String) {
        chosen = machine
        settings.edit { putString("machine", machine) }
    }

    /**
     * Opens the chat of a notification that was tapped. If its machine's page isn't there yet, that opens on
     * the chat.
     */
    fun openWanted() {
        val wanted = notices.wanted ?: return
        if (phone.machines.all.none { it.id == wanted.machine }) {
            notices.wanted = null
            return
        }
        choose(wanted.machine.text)
        sheet = null
        val opened = page?.takeIf { it.machine == wanted.machine } ?: return
        notices.wanted = null
        opened.show(wanted.chat)
    }

    val permissionQuestion = rememberLauncherForActivityResult(RequestPermission()) { notices.setAnswered() }
    DisposableEffect(notices) {
        // `Notices` asks only where there is such a permission.
        @SuppressLint("InlinedApi")
        notices.onAsk = { permissionQuestion.launch(Manifest.permission.POST_NOTIFICATIONS) }
        onDispose { notices.onAsk = null }
    }
    LaunchedEffect(notices.wanted) { openWanted() }

    LifecycleStartEffect(Unit) {
        if (hasAppeared) scope.launch { page?.refresh() }
        hasAppeared = true
        scope.launch { notices.tidyUp() }
        scope.launch { notices.arrange() }
        onStopOrDispose {}
    }
    LaunchedEffect(current?.id.takeIf { hasAppeared }) {
        page?.close()
        page = null
        notices.visible = null
        if (!hasAppeared || current == null) return@LaunchedEffect
        val new = MachinePage(current.id, phone, notices, storage, context, screen, picked, inbox, oldestWebView)
        new.onMachines = { sheet = Sheet.Machines }
        new.onChat = { chat -> notices.visible = chat?.let { Notices.VisibleChat(current.id, it) } }
        page = new
        openWanted()
        new.open()
    }
    DisposableEffect(Unit) {
        onDispose {
            page?.close()
            // `Notices` outlives this screen.
            notices.visible = null
        }
    }

    LaunchedEffect(wantsMachines) {
        if (wantsMachines && machines.isNotEmpty() && sheet == null) sheet = Sheet.Machines
        onMachinesShown()
    }

    val ids = machines.map { it.id }
    var known by remember { mutableStateOf(ids) }
    LaunchedEffect(ids) {
        // The pairing screen is then the only one, and nothing is on top of it.
        if (ids.isEmpty()) sheet = null
        ids.find { it !in known }?.let { choose(it.text) }
        // Not as part of this effect, which the next change ends.
        if (ids != known) scope.launch { notices.arrange() }
        known = ids
        // At the start too, for what couldn't be deleted before.
        storage.deleteAll(besides = ids)
    }
    var wasUnderway by remember { mutableStateOf(false) }
    LaunchedEffect(pairing) {
        if (wasUnderway && pairing == Phone.Pairing.Idle) sheet = null
        wasUnderway = pairing == Phone.Pairing.Underway
    }

    // Pairing can also start from a link, and its result has to be seen. A machine is saved shortly before
    // its pairing is finished.
    val isPairing = pairing == Phone.Pairing.Underway || pairing is Phone.Pairing.Failed
    val opened = page
    when {
        current == null || sheet == Sheet.Pairing || isPairing -> {
            val close = {
                sheet = null
                phone.clearFailure()
            }
            PairingView(phone, onClose = close.takeIf { current != null })
        }
        sheet == Sheet.Machines -> {
            BackHandler { sheet = null }
            MachinesView(
                phone, current.id,
                onChoose = {
                    choose(it.id.text)
                    sheet = null
                },
                onAdd = { sheet = Sheet.Pairing })
        }
        opened != null && opened.machine == current.id ->
            MachinePageView(opened, current, onMachines = { sheet = Sheet.Machines })
        else -> Box(Modifier.fillMaxSize().background(colorResource(R.color.panel)))
    }
    PairingQuestion(phone)
}

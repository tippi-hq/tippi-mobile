package dev.tippi.mobile

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.colorResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.tippi.mobile.link.ScannedCode
import dev.tippi.mobile.machines.MachinesView
import dev.tippi.mobile.machines.Phone
import dev.tippi.mobile.pairing.PairingQuestion
import dev.tippi.mobile.pairing.PairingView

class MainActivity : ComponentActivity() {
    private val app get() = application as? TippiApp
    private val phone get() = app?.phone

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        app?.openPhone()
        // Android hands over the same link again after a rotation, and when reopened from recent apps.
        val isOld = intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0
        if (savedInstanceState == null && !isOld) open(intent)
        setContent { phone?.let { RootView(it) } ?: KeysUnreadable() }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        open(intent)
    }

    override fun onStart() {
        super.onStart()
        // The keys may be readable now, if they weren't before.
        app?.openPhone()
        phone?.isOnScreen = true
    }

    override fun onStop() {
        super.onStop()
        // A rotation is over in a moment, so the link stays.
        if (!isChangingConfigurations) phone?.isOnScreen = false
    }

    private fun open(intent: Intent) {
        intent.dataString?.let(ScannedCode::parse)?.let { phone?.ask(it) }
    }
}

/** Pairing until there is a machine, then the machines. */
@Composable
fun RootView(phone: Phone) {
    /** Whether the pairing screen is open on top of the machines. */
    var isAdding by rememberSaveable { mutableStateOf(false) }
    val pairing = phone.pairing
    var wasUnderway by remember { mutableStateOf(false) }
    LaunchedEffect(pairing) {
        if (wasUnderway && pairing == Phone.Pairing.Idle) isAdding = false
        wasUnderway = pairing == Phone.Pairing.Underway
    }
    val close = {
        isAdding = false
        phone.clearFailure()
    }

    val hasMachines = phone.machines.all.isNotEmpty()
    // Pairing can also start from a link, and its result has to be seen.
    val isPairing = pairing == Phone.Pairing.Underway || pairing is Phone.Pairing.Failed
    if (!hasMachines || isAdding || isPairing) {
        PairingView(phone, onClose = close.takeIf { hasMachines })
    } else {
        MachinesView(phone, onAdd = { isAdding = true })
    }
    PairingQuestion(phone)
}

@Composable
private fun KeysUnreadable() {
    Column(
        Modifier.fillMaxSize().background(colorResource(R.color.panel)).safeDrawingPadding().padding(24.dp),
    ) {
        Words(
            stringResource(R.string.keys_unreadable), size = 24.sp, color = R.color.strong,
            weight = FontWeight.SemiBold)
        Words(stringResource(R.string.keys_unreadable_detail), size = 14.5.sp)
    }
}

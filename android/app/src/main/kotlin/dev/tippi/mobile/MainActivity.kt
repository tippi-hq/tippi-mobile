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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.colorResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.tippi.mobile.files.SystemFileScreen
import dev.tippi.mobile.link.ScannedCode
import dev.tippi.mobile.push.NoticeOrigin

class MainActivity : ComponentActivity() {
    private val app get() = application as? TippiApp
    private val phone get() = app?.phone

    private val screen = SystemFileScreen(this)

    /** Whether the list of machines was asked for from the app's icon. */
    private var wantsMachines by mutableStateOf(false)

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        app?.openPhone()
        // Android hands over the same link again after a rotation, and when reopened from recent apps.
        val isOld = intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0
        if (savedInstanceState == null && !isOld) open(intent)
        setContent {
            val phone = phone
            val app = app
            val notices = app?.notices
            if (phone == null || notices == null) KeysUnreadable()
            else RootView(phone, notices, screen, app.picked, app.inbox, wantsMachines) { wantsMachines = false }
        }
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
        // Any app can send this, so it only shows the list.
        if (intent.action == SHOW_MACHINES) wantsMachines = true
        // Any app can send this one too, and it only leads to a chat.
        if (intent.action == SHOW_CHAT) NoticeOrigin.of(intent.extras)?.let { app?.notices?.wanted = it }
        app?.inbox?.receive(intent)
        intent.dataString?.let(ScannedCode::parse)?.let { phone?.ask(it) }
    }

    companion object {
        /** As in `shortcuts.xml`. */
        private const val SHOW_MACHINES = "dev.tippi.mobile.MACHINES"

        /** What a tapped notification asks for. */
        const val SHOW_CHAT = "dev.tippi.mobile.CHAT"
    }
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

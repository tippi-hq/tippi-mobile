package dev.tippi.mobile.pairing

import androidx.activity.compose.BackHandler
import androidx.annotation.StringRes
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.text.input.placeCursorAtEnd
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.res.colorResource
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.tippi.mobile.R
import dev.tippi.mobile.Words
import dev.tippi.mobile.link.LinkError
import dev.tippi.mobile.link.PairingCode
import dev.tippi.mobile.link.ScannedCode
import dev.tippi.mobile.link.TypedCode
import dev.tippi.mobile.link.now
import dev.tippi.mobile.machines.Phone
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * How to pair this phone with a computer or server: by camera, or by typing the code. [onClose] goes back
 * to the machines, if there are any.
 */
@Composable
fun PairingView(phone: Phone, onClose: (() -> Unit)?) {
    val typed = rememberTextFieldState()
    /** Why the last thing typed or scanned wasn't even a code. */
    var notACode by remember { mutableStateOf<Int?>(null) }
    val pairing = phone.pairing
    val isPairing = pairing == Phone.Pairing.Underway
    val failure = (pairing as? Phone.Pairing.Failed)?.error?.explanation?.let { stringResource(it) }
    val scanInstead = if (phone.mayNeedToScan) " " + stringResource(R.string.pairing_scan_instead) else ""
    val problem = notACode?.let { stringResource(it) } ?: failure?.plus(scanInstead)

    var lastScanned by remember { mutableStateOf<String?>(null) }
    var failedAt by remember { mutableStateOf<Duration?>(null) }

    LaunchedEffect(pairing) {
        // What happens with a real code is newer.
        if (pairing != Phone.Pairing.Idle) notACode = null
        failedAt = if (pairing is Phone.Pairing.Failed) now() else null
    }

    fun submit() {
        val code = PairingCode.parse(typed.text.toString())
        notACode = if (code == null) R.string.pairing_not_a_code else null
        if (code != null) typed.clearText()
        when (code) {
            is TypedCode -> phone.pair(code)
            is ScannedCode -> phone.ask(code)
            null -> Unit
        }
    }

    BackHandler(enabled = onClose != null) { onClose?.invoke() }
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(colorResource(R.color.panel))
            .verticalScroll(rememberScrollState())
            .safeDrawingPadding()
            .padding(horizontal = 24.dp, vertical = 40.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(22.dp),
    ) {
        Image(
            painter = painterResource(R.drawable.logo),
            contentDescription = stringResource(R.string.app_name),
            colorFilter = ColorFilter.tint(colorResource(R.color.strong)),
        )
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Words(
                stringResource(R.string.pairing_title), Modifier.semantics { heading() }, 24.sp,
                R.color.strong, FontWeight.SemiBold, TextAlign.Center)
            Words(stringResource(R.string.pairing_steps), size = 14.5.sp, align = TextAlign.Center)
        }
        Viewfinder(isPairing) { text ->
            // The camera often still sees the code that just failed. Asking again would hide the reason.
            val hasJustFailed = failedAt?.let { now() - it < 5.seconds } ?: false
            if (text != lastScanned || !hasJustFailed) {
                lastScanned = text
                val code = ScannedCode.parse(text)
                notACode = if (code == null) R.string.pairing_not_tippi else null
                if (code != null) phone.ask(code)
            }
        }
        if (problem != null) {
            Words(
                problem, Modifier.semantics { liveRegion = LiveRegionMode.Polite }, 14.5.sp, R.color.danger,
                align = TextAlign.Center)
        }
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            val line = Modifier.weight(1f).height(1.dp).background(colorResource(R.color.line))
            Box(line)
            Words(stringResource(R.string.pairing_or), color = R.color.faint)
            Box(line)
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            CodeField(typed, Modifier.weight(1f), isEnabled = !isPairing, onDone = ::submit)
            Box(
                Modifier.clip(RoundedCornerShape(12.dp)).background(colorResource(R.color.strong))
                    .clickable(!isPairing && typed.text.isNotEmpty(), role = Role.Button, onClick = ::submit)
                    .heightIn(min = 48.dp).padding(horizontal = 20.dp),
                contentAlignment = Alignment.Center,
            ) {
                Words(
                    stringResource(R.string.pairing_pair), size = 15.sp, color = R.color.on_strong,
                    weight = FontWeight.Medium)
            }
        }
        Words(stringResource(R.string.pairing_note), color = R.color.faint, align = TextAlign.Center)
    }
}

@Composable
private fun CodeField(
    state: TextFieldState, modifier: Modifier, isEnabled: Boolean, onDone: () -> Unit,
) {
    val label = stringResource(R.string.pairing_code)
    val style = TextStyle(colorResource(R.color.strong), 16.sp, fontFamily = FontFamily.Monospace)
    BasicTextField(
        state, modifier.semantics { contentDescription = label },
        enabled = isEnabled,
        inputTransformation = {
            val text = asCharSequence().toString()
            val shown = TypedCode.whileTyping(text, originalText.toString())
            if (shown != text) {
                val cursor = selection
                replace(0, length, shown)
                // In the middle only the case changes, and the cursor stays there.
                if (shown.length == text.length) selection = cursor else placeCursorAtEnd()
            }
        },
        textStyle = style,
        lineLimits = TextFieldLineLimits.SingleLine,
        cursorBrush = SolidColor(colorResource(R.color.strong)),
        keyboardOptions = KeyboardOptions(
            KeyboardCapitalization.Characters, autoCorrectEnabled = false, KeyboardType.Password,
            ImeAction.Go),
        onKeyboardAction = { onDone() },
        decorator = { field ->
            Box(
                Modifier.fillMaxWidth().heightIn(min = 48.dp)
                    .border(1.dp, colorResource(R.color.field_line), RoundedCornerShape(12.dp))
                    .padding(horizontal = 14.dp),
                contentAlignment = Alignment.CenterStart,
            ) {
                if (state.text.isEmpty()) Words(label, size = 16.sp, color = R.color.faint)
                field()
            }
        },
    )
}

/** What to tell the user when pairing fails. */
@get:StringRes
private val LinkError.explanation
    get() = when (this) {
        LinkError.CodeUnknown, LinkError.NotPaired -> R.string.pairing_expired
        LinkError.CodeWrong -> R.string.pairing_wrong
        LinkError.Offline, LinkError.SessionLost -> R.string.pairing_no_answer
        LinkError.Closed, LinkError.Timeout, LinkError.SignInFailed -> R.string.pairing_no_connection
        LinkError.DifferentRelay -> R.string.pairing_other_relay
        LinkError.TooManyPeers -> R.string.pairing_too_many_machines
        LinkError.TooManyFinds -> R.string.pairing_too_many_tries
        LinkError.StorageFailed -> R.string.pairing_not_saved
        LinkError.Busy, LinkError.TooLarge, LinkError.Refused -> R.string.pairing_failed
    }

package dev.tippi.mobile.pairing

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import dev.tippi.mobile.Question
import dev.tippi.mobile.R
import dev.tippi.mobile.WordButton
import dev.tippi.mobile.machines.Phone

/** Asks before pairing with a code that the user didn't type, because a link can come from anyone. */
@Composable
fun PairingQuestion(phone: Phone) {
    val asking = phone.pairing as? Phone.Pairing.Asking ?: return
    Question(
        stringResource(R.string.pairing_question),
        stringResource(R.string.pairing_question_detail, asking.code.relay.host),
        onDismiss = { phone.answer(false) },
    ) {
        WordButton(stringResource(R.string.cancel)) { phone.answer(false) }
        WordButton(stringResource(R.string.pairing_pair)) { phone.answer(true) }
    }
}

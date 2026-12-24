package dev.tippi.mobile.machines

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.colorResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.tippi.mobile.Question
import dev.tippi.mobile.R
import dev.tippi.mobile.WordButton
import dev.tippi.mobile.Words
import dev.tippi.mobile.link.DeviceID
import dev.tippi.mobile.link.LinkException

/** The machines this phone is paired with. [current] is the one whose web UI is open. */
@Composable
fun MachinesView(phone: Phone, current: DeviceID, onChoose: (Machine) -> Unit, onAdd: () -> Unit) {
    var unpairing by remember { mutableStateOf<Machine?>(null) }
    var couldNotSave by remember { mutableStateOf(false) }
    Column(
        Modifier.fillMaxSize().background(colorResource(R.color.panel)).verticalScroll(rememberScrollState())
            .safeDrawingPadding().padding(horizontal = 12.dp, vertical = 24.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Words(
                stringResource(R.string.machines_title),
                Modifier.weight(1f).padding(start = 12.dp).semantics { heading() }, 24.sp, R.color.strong,
                FontWeight.SemiBold)
            WordButton(stringResource(R.string.machines_add), onClick = onAdd)
        }
        Column(
            Modifier.padding(horizontal = 4.dp, vertical = 12.dp).clip(RoundedCornerShape(12.dp))
                .background(colorResource(R.color.raised)),
        ) {
            for (machine in phone.machines.all) {
                val unpair = stringResource(R.string.machines_unpair_named, machine.shownName)
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Row(
                        Modifier.weight(1f).clickable(role = Role.Button) { onChoose(machine) }
                            .heightIn(min = 48.dp).padding(horizontal = 12.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Words(machine.shownName, Modifier.weight(1f, fill = false), 16.sp, R.color.strong)
                        if (machine.id == current) {
                            Words(stringResource(R.string.machines_open_now), color = R.color.faint)
                        }
                    }
                    WordButton(
                        stringResource(R.string.machines_unpair),
                        Modifier.semantics { contentDescription = unpair }, R.color.danger,
                    ) { unpairing = machine }
                }
            }
        }
    }

    unpairing?.let { machine ->
        Question(
            stringResource(R.string.machines_unpair_question, machine.shownName),
            stringResource(R.string.machines_unpair_detail), onDismiss = { unpairing = null },
        ) {
            WordButton(stringResource(R.string.cancel)) { unpairing = null }
            WordButton(stringResource(R.string.machines_unpair), color = R.color.danger) {
                unpairing = null
                try {
                    phone.unpair(machine)
                } catch (_: LinkException) {
                    couldNotSave = true
                }
            }
        }
    }
    if (couldNotSave) {
        Question(
            stringResource(R.string.machines_not_unpaired), stringResource(R.string.restart_phone),
            onDismiss = { couldNotSave = false },
        ) { WordButton(stringResource(R.string.ok)) { couldNotSave = false } }
    }
}

val Machine.shownName: String
    @Composable get() = name ?: stringResource(R.string.machines_unnamed)

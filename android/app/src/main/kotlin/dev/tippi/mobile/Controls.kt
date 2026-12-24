package dev.tippi.mobile

import androidx.annotation.ColorRes
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.colorResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogWindowProvider

/** Text in one of the app's colours. */
@Composable
fun Words(
    text: String,
    modifier: Modifier = Modifier,
    size: TextUnit = 13.sp,
    @ColorRes color: Int = R.color.body_text,
    weight: FontWeight = FontWeight.Normal,
    align: TextAlign = TextAlign.Start,
) = BasicText(
    text, modifier,
    TextStyle(
        color = colorResource(color), fontSize = size, fontWeight = weight, lineHeight = size * 1.4,
        textAlign = align),
)

/** A button that is only words. */
@Composable
fun WordButton(
    text: String, modifier: Modifier = Modifier, @ColorRes color: Int = R.color.strong, onClick: () -> Unit,
) = Box(
    Modifier.clip(RoundedCornerShape(8.dp)).clickable(role = Role.Button, onClick = onClick)
        .heightIn(min = 48.dp).padding(horizontal = 12.dp).then(modifier),
    contentAlignment = Alignment.Center,
) {
    Words(text, size = 15.sp, color = color, weight = FontWeight.Medium)
}

/** Asks or tells something, on top of everything else. */
@Composable
fun Question(title: String, detail: String, onDismiss: () -> Unit, buttons: @Composable () -> Unit) =
    Dialog(onDismiss) {
        // Another app could show something harmless on top and let the tap through to the question.
        val window = (LocalView.current.parent as? DialogWindowProvider)?.window
        SideEffect { window?.decorView?.filterTouchesWhenObscured = true }
        Column(
            Modifier.clip(RoundedCornerShape(20.dp)).background(colorResource(R.color.panel))
                .padding(start = 24.dp, top = 24.dp, end = 12.dp, bottom = 12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Words(title, size = 18.sp, color = R.color.strong, weight = FontWeight.SemiBold)
            Words(detail, Modifier.padding(end = 12.dp), size = 14.5.sp)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) { buttons() }
        }
    }

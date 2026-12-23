package dev.tippi.mobile.pairing

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts.RequestPermission
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.colorResource
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import dev.tippi.mobile.R
import dev.tippi.mobile.WordButton
import dev.tippi.mobile.Words

/** The square that shows the camera, or why it can't. */
@Composable
fun Viewfinder(isPairing: Boolean, onScan: (String) -> Unit) {
    val context = LocalContext.current
    var isAllowed by remember { mutableStateOf(context.mayUseCamera()) }
    var hasFailed by remember { mutableStateOf(false) }
    var wasRefused by rememberSaveable { mutableStateOf(false) }
    val permission = rememberLauncherForActivityResult(RequestPermission()) {
        isAllowed = it
        wasRefused = !it
    }
    // It may have been changed in Settings in the meantime.
    LifecycleResumeEffect(Unit) {
        isAllowed = context.mayUseCamera()
        onPauseOrDispose {}
    }

    val shape = RoundedCornerShape(20.dp)
    Box(
        Modifier.size(250.dp).clip(shape).background(colorResource(R.color.raised))
            .border(1.dp, colorResource(R.color.line), shape),
        contentAlignment = Alignment.Center,
    ) {
        when {
            isPairing -> Reason(R.string.pairing_underway)
            hasFailed || !context.packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY) ->
                Reason(R.string.pairing_no_camera)
            isAllowed -> Scanner(onNoCamera = { hasFailed = true }, onScan)
            wasRefused -> Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Reason(R.string.pairing_camera_denied)
                WordButton(stringResource(R.string.pairing_open_settings)) { context.openSettings() }
            }
            else -> Column(
                Modifier.matchParentSize()
                    .clickable(role = Role.Button) { permission.launch(Manifest.permission.CAMERA) },
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterVertically),
            ) {
                Image(
                    painterResource(R.drawable.viewfinder), contentDescription = null,
                    colorFilter = ColorFilter.tint(colorResource(R.color.faint)))
                Words(stringResource(R.string.pairing_scan), color = R.color.faint)
            }
        }
        Corners(Modifier.matchParentSize().padding(14.dp))
    }
}

@Composable
private fun Reason(text: Int) =
    Words(
        stringResource(text), Modifier.padding(horizontal = 24.dp), color = R.color.faint,
        align = TextAlign.Center)

/** The four corners around the camera view: one rounded square, showing only near its corners. */
@Composable
private fun Corners(modifier: Modifier) {
    val color = colorResource(R.color.strong)
    Canvas(modifier) {
        val stroke = 3.dp.toPx()
        val square = Path().apply {
            val edges = Rect(Offset.Zero, size).deflate(stroke / 2)
            addRoundRect(RoundRect(edges, CornerRadius(12.dp.toPx())))
        }
        val length = 34.dp.toPx()
        for (x in listOf(1f, -1f)) for (y in listOf(1f, -1f)) scale(x, y) {
            clipRect(right = length, bottom = length) { drawPath(square, color, style = Stroke(stroke)) }
        }
    }
}

private fun Context.mayUseCamera() =
    checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

private fun Context.openSettings() = startActivity(
    Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)))

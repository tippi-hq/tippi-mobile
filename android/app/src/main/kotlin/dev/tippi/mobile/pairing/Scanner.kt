package dev.tippi.mobile.pairing

import androidx.camera.compose.CameraXViewfinder
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.SurfaceRequest
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.lifecycle.awaitInstance
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.google.zxing.BinaryBitmap
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.ReaderException
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import dev.tippi.mobile.R
import dev.tippi.mobile.link.now
import java.util.concurrent.Executors
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.awaitCancellation

/** The camera, looking for QR codes. It tells of each code once, until that has been out of view. */
@Composable
fun Scanner(onScan: (String) -> Unit) {
    val context = LocalContext.current
    val owner = LocalLifecycleOwner.current
    val latestOnScan by rememberUpdatedState(onScan)
    var request by remember { mutableStateOf<SurfaceRequest?>(null) }

    LaunchedEffect(owner) {
        val preview = Preview.Builder().build().apply { setSurfaceProvider { request = it } }
        val analysis = ImageAnalysis.Builder().build()
        val worker = Executors.newSingleThreadExecutor()
        var last: String? = null
        var lastSeenAt = now()
        analysis.setAnalyzer(worker) { image ->
            val text = image.use(::readCode)
            context.mainExecutor.execute {
                if (text != null) {
                    // Not every picture is sharp enough, so one without the code means nothing.
                    val isNew = text != last || now() - lastSeenAt > 2.seconds
                    last = text
                    lastSeenAt = now()
                    if (isNew) latestOnScan(text)
                }
            }
        }
        val cameras = ProcessCameraProvider.awaitInstance(context)
        try {
            val camera = CameraSelector.DEFAULT_BACK_CAMERA.takeIf(cameras::hasCamera)
                ?: CameraSelector.DEFAULT_FRONT_CAMERA
            cameras.bindToLifecycle(owner, camera, preview, analysis)
            awaitCancellation()
        } finally {
            cameras.unbind(preview, analysis)
            worker.shutdown()
        }
    }

    val description = stringResource(R.string.pairing_camera)
    request?.let {
        CameraXViewfinder(it, Modifier.fillMaxSize().semantics { contentDescription = description })
    }
}

/** Returns the text of a QR code in the picture, if there is one. */
private fun readCode(image: ImageProxy): String? {
    // The first plane is brightness, which is all a QR code needs.
    val plane = image.planes[0]
    val brightness = ByteArray(plane.buffer.remaining()).also(plane.buffer::get)
    // The last row can be shorter than the rest.
    val height = brightness.size / plane.rowStride
    val source = PlanarYUVLuminanceSource(
        brightness, plane.rowStride, height, 0, 0, minOf(image.width, plane.rowStride), height, false)
    return try {
        QRCodeReader().decode(BinaryBitmap(HybridBinarizer(source))).text
    } catch (_: ReaderException) {
        null
    }
}

package dev.tippi.mobile.pairing

import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import dev.tippi.mobile.link.FakeMachine
import dev.tippi.mobile.link.Primitives
import java.nio.ByteBuffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ScannerTest {
    private val width = 640
    private val height = 480

    /** Cameras often leave unused bytes after each row, though not always after the last one. */
    private val rowStride = 704

    @Test
    fun codesAreRead() {
        val link = FakeMachine().link()
        val code = QRCodeWriter().encode(link, BarcodeFormat.QR_CODE, width, height)
        val picture = ByteArray(rowStride * (height - 1) + width)
        for (y in 0 until height) for (x in 0 until width) {
            picture[y * rowStride + x] = if (code[x, y]) 0 else -1
        }
        assertEquals(link, readCode(ByteBuffer.wrap(picture), rowStride, width))
    }

    @Test
    fun picturesWithoutACodeAreNothing() {
        for (picture in listOf(ByteArray(rowStride * height), Primitives.random(rowStride * height))) {
            assertNull(readCode(ByteBuffer.wrap(picture), rowStride, width))
        }
    }
}

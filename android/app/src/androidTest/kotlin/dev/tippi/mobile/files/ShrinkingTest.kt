package dev.tippi.mobile.files

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.media.ExifInterface
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.MediaMuxer
import android.os.Build
import androidx.core.graphics.createBitmap
import androidx.test.platform.app.InstrumentationRegistry
import dev.tippi.mobile.machines.fromBase64
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assume.assumeFalse
import org.junit.Test

/** Photos and videos on their way to a machine. */
class ShrinkingTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val folder = context.cacheDir.resolve("test files")

    @After
    fun delete() {
        folder.deleteRecursively()
    }

    private fun shrink(file: LocalFile) = runBlocking { file.shrunk(folder, context) }

    /** A photo as a camera makes it: lying on its side, and saying where it was taken. */
    private fun photo(width: Int, height: Int): LocalFile {
        val file = LocalFile.place("IMG_1.jpeg", folder)
        file.outputStream().use { createBitmap(width, height).compress(Bitmap.CompressFormat.JPEG, 80, it) }
        ExifInterface(file).apply {
            setAttribute(ExifInterface.TAG_ORIENTATION, "${ExifInterface.ORIENTATION_ROTATE_90}")
            setAttribute(ExifInterface.TAG_GPS_LATITUDE, "52/1,22/1,0/1")
            setAttribute(ExifInterface.TAG_GPS_LATITUDE_REF, "N")
            saveAttributes()
        }
        return LocalFile(file, "IMG_1.jpeg", "image/jpeg")
    }

    @Test
    fun aPhotoBecomesASmallJPEGThatSaysNothingOfThePlace() {
        for ((size, expected) in listOf((4000 to 3000) to (1500 to 2000), (300 to 200) to (200 to 300))) {
            val original = photo(size.first, size.second)
            assertNotNull(ExifInterface(original.file).getAttribute(ExifInterface.TAG_GPS_LATITUDE))
            val small = shrink(original)
            assertEquals("IMG_1.jpg" to "image/jpeg", small.name to small.type)
            val about = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(small.file.path, about)
            // Upright now, so it is the other way around.
            assertEquals(expected, about.outWidth to about.outHeight)
            assertNull(ExifInterface(small.file).getAttribute(ExifInterface.TAG_GPS_LATITUDE))
        }
    }

    @Test
    fun whatWasTransparentBecomesWhite() {
        val file = LocalFile.place("a.png", folder)
        file.outputStream().use { createBitmap(20, 20).compress(Bitmap.CompressFormat.PNG, 100, it) }
        val small = shrink(LocalFile(file, "a.png", "image/png"))
        assertEquals(Color.WHITE, BitmapFactory.decodeFile(small.file.path).getPixel(10, 10))
    }

    @Test
    fun whatIsNoPhotoStaysAsItIs() {
        // One pixel, which Android can read, and a photo of it wouldn't move.
        val gif = "R0lGODlhAQABAIAAAAAAAP///yH5BAEAAAAALAAAAAABAAEAAAIBRAA7".fromBase64() ?: ByteArray(0)
        assertNotNull(BitmapFactory.decodeByteArray(gif, 0, gif.size))
        for (content in listOf(gif, "<svg xmlns='http://www.w3.org/2000/svg'/>".encodeToByteArray(), ByteArray(0))) {
            val place = LocalFile.place("a", folder).apply { writeBytes(content) }
            for (type in listOf("image/gif", "image/jpeg", "video/mp4", "application/pdf")) {
                val file = LocalFile(place, "a", type)
                assertSame(file, shrink(file))
            }
        }
    }

    @Test
    fun aPhotoOrVideoByAnotherNameSaysNothingOfThePlaceEither() {
        for (type in listOf("image/jpg", "IMAGE/JPEG", "application/octet-stream", "video/mp4")) {
            val small = shrink(LocalFile(photo(300, 200).file, "a", type))
            assertEquals("a.jpg" to "image/jpeg", small.name to small.type)
            assertNull(ExifInterface(small.file).getAttribute(ExifInterface.TAG_GPS_LATITUDE))
        }
        val video = shrink(LocalFile(video(640, 352).file, "a", "application/octet-stream"))
        assertNull(about(video.file, MediaMetadataRetriever.METADATA_KEY_LOCATION))
    }

    @Test
    fun aLargeVideoBecomes720pAndSaysNothingOfThePlace() {
        // The only encoder of Android 10's emulator can't read the frames that the emulator draws.
        assumeFalse(Build.VERSION.SDK_INT == Build.VERSION_CODES.Q && Build.HARDWARE == "ranchu")
        shrinkVideo(1920 to 1080, 1280 to 720)
    }

    @Test
    fun aSmallVideoKeepsItsSizeAndSaysNothingOfThePlace() = shrinkVideo(640 to 352, 640 to 352)

    private fun shrinkVideo(size: Pair<Int, Int>, expected: Pair<Int, Int>) {
        val original = video(size.first, size.second)
        assertNotNull(about(original.file, MediaMetadataRetriever.METADATA_KEY_LOCATION))
        val small = shrink(original)
        assertEquals("IMG_2.mp4" to "video/mp4", small.name to small.type)
        val sides = listOf(
            MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH, MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)
        assertEquals(expected.toList(), sides.map { about(small.file, it)?.toInt() })
        assertNull(about(small.file, MediaMetadataRetriever.METADATA_KEY_LOCATION))
    }

    private fun about(video: File, key: Int): String? =
        MediaMetadataRetriever().use { it.apply { setDataSource(video.path) }.extractMetadata(key) }

    /** A few frames of nothing, taken in Amsterdam. */
    private fun video(width: Int, height: Int): LocalFile {
        val file = LocalFile.place("IMG_2.MOV", folder)
        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
            setInteger(MediaFormat.KEY_BIT_RATE, 1_000_000)
            setInteger(MediaFormat.KEY_FRAME_RATE, 30)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
        }
        val encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        val muxer = MediaMuxer(file.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        muxer.setLocation(52.37f, 4.89f)
        encoder.start()
        val info = MediaCodec.BufferInfo()
        var frame = 0
        var track = 0
        while (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM == 0) {
            if (frame <= FRAMES) {
                val input = encoder.dequeueInputBuffer(10_000)
                if (input >= 0) {
                    val isLast = frame == FRAMES
                    val size = if (isLast) 0 else width * height * 3 / 2
                    val flags = if (isLast) MediaCodec.BUFFER_FLAG_END_OF_STREAM else 0
                    encoder.queueInputBuffer(input, 0, size, frame * 33_333L, flags)
                    frame += 1
                }
            }
            val output = encoder.dequeueOutputBuffer(info, 10_000)
            if (output == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                track = muxer.addTrack(encoder.outputFormat)
                muxer.start()
            } else if (output >= 0) {
                val isContent = info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0
                if (isContent) encoder.getOutputBuffer(output)?.let { muxer.writeSampleData(track, it, info) }
                encoder.releaseOutputBuffer(output, false)
            }
        }
        encoder.release()
        muxer.stop()
        muxer.release()
        return LocalFile(file, "IMG_2.MOV", "video/quicktime")
    }

    private companion object {
        const val FRAMES = 10
    }
}

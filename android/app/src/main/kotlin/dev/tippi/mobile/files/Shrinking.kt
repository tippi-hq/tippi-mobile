package dev.tippi.mobile.files

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ImageDecoder
import android.media.MediaMetadataRetriever
import android.os.Handler
import android.os.Looper
import androidx.annotation.OptIn
import androidx.core.graphics.createBitmap
import androidx.core.net.toUri
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.container.Mp4OrientationData
import androidx.media3.effect.Presentation
import androidx.media3.transformer.Composition
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.Effects
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.InAppMp4Muxer
import androidx.media3.transformer.Transformer
import java.io.File
import java.io.IOException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext

private const val MOST_PIXELS = 2000
/** Some kinds can only be read whole, and no camera makes larger ones. */
private const val MOST_DECODED = 250_000_000L
private const val VIDEO_LINES = 720
private const val JPEG_QUALITY = 80

/** Others lose something as a photo: a GIF its movement, a drawing its layers. */
private val PHOTOS = setOf(
    "image/jpeg", "image/png", "image/heic", "image/heif", "image/webp", "image/bmp", "image/x-ms-bmp",
    // What Android calls every camera's raw photos.
    "image/x-adobe-dng")

/**
 * A copy in [folder] that is small enough for a phone's connection, or the file itself if it is neither a photo
 * nor a video. That also leaves out where they were taken. Throws an `IOException` for one that is broken.
 */
suspend fun LocalFile.shrunk(folder: File, context: Context): LocalFile {
    // What the other app calls it says little, and a photo by another name says where it was taken too.
    val isPhoto = withContext(Dispatchers.IO) { isPhoto(file) }
    val lines = if (isPhoto) null else withContext(Dispatchers.IO) { shortSide(file) }
    if (!isPhoto && lines == null) return this
    val name = name.substringBeforeLast('.') + if (isPhoto) ".jpg" else ".mp4"
    val small = LocalFile(LocalFile.place(name, folder), name, if (isPhoto) "image/jpeg" else MimeTypes.VIDEO_MP4)
    try {
        if (lines == null) withContext(Dispatchers.IO) { shrinkPhoto(file, small.file) }
        else shrinkVideo(file, lines, small.file, context)
        return small
    } catch (failure: IOException) {
        small.delete()
        throw failure
    }
}

private fun isPhoto(file: File): Boolean {
    val about = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeFile(file.path, about)
    return about.outMimeType in PHOTOS
}

private fun shrinkPhoto(from: File, to: File) {
    // It turns the photo upright by itself.
    val photo = ImageDecoder.decodeBitmap(ImageDecoder.createSource(from)) { decoder, info, _ ->
        decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        if (info.size.width.toLong() * info.size.height > MOST_DECODED) throw IOException()
        val longest = maxOf(info.size.width, info.size.height)
        if (longest > MOST_PIXELS) {
            decoder.setTargetSize(
                maxOf(1, info.size.width * MOST_PIXELS / longest), maxOf(1, info.size.height * MOST_PIXELS / longest))
        }
    }
    val isWritten = to.outputStream().use { onWhite(photo).compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, it) }
    if (!isWritten) throw IOException()
}

/** A JPEG has no transparency, and black would hide the text of many a screenshot or drawing. */
private fun onWhite(photo: Bitmap): Bitmap {
    if (!photo.hasAlpha()) return photo
    return createBitmap(photo.width, photo.height).also {
        val canvas = Canvas(it)
        canvas.drawColor(Color.WHITE)
        canvas.drawBitmap(photo, 0f, 0f, null)
    }
}

// Media3 calls most of what it has for this unstable. Its version is pinned.
@OptIn(UnstableApi::class)
private suspend fun shrinkVideo(from: File, lines: Int, to: File, context: Context) {
    val effects = if (lines > VIDEO_LINES) listOf(Presentation.createForShortSide(VIDEO_LINES)) else emptyList()
    val video = EditedMediaItem.Builder(MediaItem.fromUri(from.toUri())).setEffects(Effects(emptyList(), effects))
    // Which way is up is all that anybody needs to know of it.
    val muxer = InAppMp4Muxer.Factory { about -> about.removeAll { it !is Mp4OrientationData } }
    withContext(Dispatchers.Main) {
        suspendCancellableCoroutine { waiting ->
            val transformer = Transformer.Builder(context).setVideoMimeType(MimeTypes.VIDEO_H264)
                .setAudioMimeType(MimeTypes.AUDIO_AAC).setMuxerFactory(muxer)
                .addListener(object : Transformer.Listener {
                    override fun onCompleted(composition: Composition, result: ExportResult) = waiting.resume(Unit)

                    override fun onError(composition: Composition, result: ExportResult, failure: ExportException) =
                        waiting.resumeWithException(IOException(failure))
                }).build()
            transformer.start(video.build(), to.path)
            // It wants to hear everything on the thread it was started on.
            waiting.invokeOnCancellation { Handler(Looper.getMainLooper()).post(transformer::cancel) }
        }
    }
}

/** How many lines a video has, or null if it is none that Android can read. */
private fun shortSide(video: File): Int? = MediaMetadataRetriever().use { about ->
    try {
        about.setDataSource(video.path)
    } catch (_: RuntimeException) {
        return null
    }
    val sides = listOf(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH, MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)
        .map { about.extractMetadata(it)?.toIntOrNull() ?: return null }
    sides.min()
}

package dev.tippi.mobile.files

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.os.storage.StorageManager
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.atomic.AtomicLong
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Photos and videos are shrunk later, so they may be larger than what is sent. */
private const val LARGEST_MEDIA = 2L * 1024 * 1024 * 1024

/** Left free on the phone, whatever another app shares. */
private const val KEPT_FREE = 500L * 1024 * 1024
private val LONGEST_SILENCE = 60.seconds
private const val LONGEST_NAME = 200

/**
 * Copies a file that the user picked, or that another app has shared, to a new folder in [folder]. Any app can
 * share anything, so nothing about it is trusted. Throws an `IOException` if it can't be read.
 */
suspend fun Context.copyIn(uri: Uri, folder: File, silence: Duration = LONGEST_SILENCE): LocalFile =
    withContext(Dispatchers.IO) {
        if (!isFromAnotherApp(uri)) throw IOException()
        var copy: LocalFile? = null
        try {
            val given = nameOf(uri)
            val type = contentResolver.getType(uri) ?: LocalFile.typeOf(given)
            val name = withEnding(given, type)
            copy = LocalFile(LocalFile.place(name, folder), name, type)
            val isMedia = type.startsWith("image/") || type.startsWith("video/")
            val most = if (isMedia) LARGEST_MEDIA else PickedFiles.LARGEST
            val room = with(getSystemService(StorageManager::class.java)) {
                getAllocatableBytes(getUuidForPath(folder)) - KEPT_FREE
            }
            val content = contentResolver.openInputStream(uri) ?: throw IOException()
            val isWhole = content.use { copy(it, copy.file, minOf(most, room), silence) }
            if (!isWhole && room < most) throw IOException()
            if (!isWhole) copy.empty()
            copy
        } catch (failure: IOException) {
            copy?.delete()
            throw failure
        } catch (failure: RuntimeException) {
            copy?.delete()
            // Whatever the other app throws gets here.
            throw IOException(failure)
        }
    }

/**
 * Whether it isn't one of this app's own files. Another app can't read those, but it could have this app read
 * them and send them on.
 */
private fun Context.isFromAnotherApp(uri: Uri): Boolean {
    if (uri.scheme != ContentResolver.SCHEME_CONTENT) return false
    // The number of a user can come before it. Android takes it off after decoding, so `host` won't do.
    val owner = uri.authority?.substringAfterLast('@')?.let { packageManager.resolveContentProvider(it, 0) }
    return owner?.packageName != packageName
}

/** What the file is called, as far as the other app says. */
fun Context.nameOf(uri: Uri): String {
    val columns = arrayOf(OpenableColumns.DISPLAY_NAME)
    val name = try {
        contentResolver.query(uri, columns, null, null, null)?.use { if (it.moveToFirst()) it.getString(0) else null }
    } catch (_: RuntimeException) {
        // The file itself may be fine.
        null
    }
    return (name?.ifBlank { null } ?: uri.lastPathSegment ?: "file").takeLast(LONGEST_NAME)
}

/** The ending tells the machine what it is, and other apps often leave it out. */
private fun withEnding(name: String, type: String): String {
    if ('.' in name.drop(1)) return name
    val ending = MimeTypeMap.getSingleton().getExtensionFromMimeType(type) ?: return name
    return "$name.$ending"
}

/** Returns false if there was more than [most]. Throws if nothing comes for as long as [silence]. */
private suspend fun copy(from: InputStream, to: File, most: Long, silence: Duration): Boolean = coroutineScope {
    val copied = AtomicLong()
    val watch = launch {
        var before = -1L
        while (copied.get() != before) {
            before = copied.get()
            delay(silence)
        }
        // A read that waits can't be cancelled, but it ends when the file is closed.
        from.close()
    }
    try {
        to.outputStream().use { out ->
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            while (true) {
                val count = from.read(buffer)
                if (count < 0) break
                if (copied.addAndGet(count.toLong()) > most) return@coroutineScope false
                out.write(buffer, 0, count)
                ensureActive()
            }
        }
        true
    } finally {
        watch.cancel()
    }
}

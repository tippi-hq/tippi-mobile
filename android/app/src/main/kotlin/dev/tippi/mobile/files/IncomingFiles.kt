package dev.tippi.mobile.files

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Photos and videos are shrunk later, so they may be larger than what is sent. */
private const val LARGEST_MEDIA = 2L * 1024 * 1024 * 1024

/**
 * Copies a file that the user picked, or that another app has shared, to a new folder in [folder]. Any app can
 * share anything, so nothing about it is trusted. Throws an `IOException` if it can't be read.
 */
suspend fun Context.copyIn(uri: Uri, folder: File): LocalFile = withContext(Dispatchers.IO) {
    if (!isFromAnotherApp(uri)) throw IOException()
    try {
        val name = nameOf(uri)
        val type = contentResolver.getType(uri) ?: LocalFile.typeOf(name)
        val isMedia = type.startsWith("image/") || type.startsWith("video/")
        val copy = LocalFile(LocalFile.place(name, folder), name, type)
        try {
            val content = contentResolver.openInputStream(uri) ?: throw IOException()
            content.use { from ->
                // One byte more is enough to see that it is too large.
                copy.file.outputStream().use { from.copyTo(it, if (isMedia) LARGEST_MEDIA else PickedFiles.LARGEST + 1) }
            }
            copy
        } catch (failure: IOException) {
            copy.delete()
            throw failure
        }
    } catch (failure: RuntimeException) {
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
    // `host` leaves out the number of a user that can come before it.
    val owner = uri.host?.let { packageManager.resolveContentProvider(it, 0) }
    return owner?.packageName != packageName
}

/** What the file is called, as far as the other app says. */
fun Context.nameOf(uri: Uri): String {
    val columns = arrayOf(OpenableColumns.DISPLAY_NAME)
    val name = contentResolver.query(uri, columns, null, null, null)?.use {
        if (it.moveToFirst()) it.getString(0) else null
    }
    return name?.ifBlank { null } ?: uri.lastPathSegment ?: "file"
}

private fun InputStream.copyTo(out: OutputStream, most: Long) {
    val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
    var left = most
    while (left > 0) {
        val count = read(buffer, 0, minOf(left, buffer.size.toLong()).toInt())
        if (count < 0) return
        out.write(buffer, 0, count)
        left -= count
    }
}

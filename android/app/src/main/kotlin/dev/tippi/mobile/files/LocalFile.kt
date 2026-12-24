package dev.tippi.mobile.files

import android.webkit.MimeTypeMap
import java.io.File
import java.io.RandomAccessFile
import java.util.UUID

/** A copy of a file that this app has to itself, in a folder of its own. */
class LocalFile(
    val file: File,
    /** As the user knows it. On disk it may be called something else. */
    val name: String,
    val type: String,
) {
    fun delete() {
        file.parentFile?.deleteRecursively()
    }

    /** It is too large to send. The page only hears its name and size, so nothing else has to stay. */
    fun empty() {
        val size = maxOf(file.length(), PickedFiles.LARGEST + 1)
        RandomAccessFile(file, "rw").use {
            it.setLength(0)
            it.setLength(size)
        }
    }

    companion object {
        /** A new folder in [folder], and the place of a file in it. Throws an `IOException` if there is no room. */
        fun place(name: String, folder: File): File {
            val own = folder.resolve(UUID.randomUUID().toString())
            if (!own.mkdirs()) throw FileSystemException(own)
            return own.resolve(safe(name))
        }

        /** A name can come from anywhere, and must not lead out of its folder or hide the file. */
        private fun safe(name: String): String {
            var safe = name.takeLast(LONGEST_NAME).map { if (it in "/\\:*?\"<>|" || isHidden(it)) '_' else it }.joinToString("")
            // Android allows 255 bytes. The end says what kind of file it is.
            while (safe.encodeToByteArray().size > LONGEST_NAME) safe = safe.drop(1)
            return safe.trimStart('.').ifEmpty { "file" }
        }

        private const val LONGEST_NAME = 200

        private fun isHidden(char: Char) =
            char.category == CharCategory.CONTROL || char.category == CharCategory.FORMAT

        fun typeOf(name: String): String =
            MimeTypeMap.getSingleton().getMimeTypeFromExtension(name.substringAfterLast('.', "").lowercase())
                ?: "application/octet-stream"
    }
}

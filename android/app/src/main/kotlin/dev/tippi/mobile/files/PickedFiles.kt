package dev.tippi.mobile.files

import dev.tippi.mobile.link.Primitives
import dev.tippi.mobile.link.base64URL
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.ConcurrentHashMap

/** A file from this phone, as the page hears of it. */
data class PhoneFile(
    val name: String, val type: String, val size: Long,
    /** Where the page can read it. None if it is too large to send. */
    val path: String?,
)

/**
 * Files from this phone that wait for the page to read them, each of them once. Everything that is on its way
 * through the app is in [folder]. Whatever is still there at the next start is left over.
 */
class PickedFiles(val folder: File) {
    private class Waiting(val file: LocalFile, val isKept: Boolean)

    /** The web view asks for them on threads of its own. */
    private val waiting = ConcurrentHashMap<String, Waiting>()

    init {
        folder.deleteRecursively()
    }

    /** Takes over a file, or leaves it to whoever keeps it. The page can read it from now on. */
    fun add(file: LocalFile, isKept: Boolean = false): PhoneFile {
        val size = file.file.length()
        val path = if (size > LARGEST) null else PATH + Primitives.random(16).base64URL
        if (path != null) waiting[path] = Waiting(file, isKept) else if (!isKept) file.delete()
        return PhoneFile(file.name, file.type, size, path)
    }

    /** Returns null for anything but a file that hasn't been read yet. */
    fun take(path: String): InputStream? {
        val found = waiting.remove(path) ?: return null
        return try {
            // What is open stays readable after the file is gone.
            FileInputStream(found.file.file)
        } catch (_: IOException) {
            null
        } finally {
            if (!found.isKept) found.file.delete()
        }
    }

    companion object {
        /** The most that a machine takes. */
        const val LARGEST = 50L * 1024 * 1024
        const val PATH = "/picked/"
    }
}

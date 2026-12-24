package dev.tippi.mobile.files

import android.content.Context
import dev.tippi.mobile.link.DeviceID
import dev.tippi.mobile.link.LinkException
import dev.tippi.mobile.machines.Phone
import dev.tippi.mobile.web.PageMessage
import java.io.File
import java.io.IOException
import java.net.URLDecoder
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** What the user picked. Files that couldn't be read are only named. */
class Picked(val files: List<LocalFile> = emptyList(), val unreadable: List<String> = emptyList())

/** Where the user picks, opens and saves files. */
interface FileScreen {
    /** Copies what the user picks to [folder]. */
    suspend fun pick(source: PageMessage.Source, folder: File): Picked

    /** Returns whether another app was found for it. */
    fun open(file: LocalFile): Boolean

    /** Returns whether the user saved it. Throws an `IOException` if that failed. */
    suspend fun save(file: LocalFile): Boolean
    fun sayUnreadable(names: List<String>)
}

/** Files between the page and the rest of the phone. docs/architecture.md describes what is said about them. */
class PageFiles(
    private val context: Context, private val machine: DeviceID, private val phone: Phone,
    private val screen: FileScreen, private val files: PickedFiles, private val inbox: SharedInbox,
) {
    enum class Status(val text: String) {
        Done("done"), Cancelled("cancelled"), TooLarge("too-large"), Failed("failed")
    }

    private val turn = Mutex()

    /** What the user picked, none if they changed their mind. Photos and videos are shrunk, unless [original]. */
    suspend fun pick(source: PageMessage.Source, original: Boolean): List<PhoneFile> {
        val picked = screen.pick(source, files.folder)
        val unreadable = picked.unreadable.toMutableList()
        // Whoever picks a file rather than a photo wants that very file.
        val staysAsItIs = original || source == PageMessage.Source.Files
        val ready = picked.files.mapNotNull { file ->
            try {
                val smaller = if (staysAsItIs) file else file.shrunk(files.folder, context)
                if (smaller !== file) file.delete()
                files.add(smaller)
            } catch (_: IOException) {
                file.delete()
                unreadable += file.name
                null
            }
        }
        if (unreadable.isNotEmpty()) screen.sayUnreadable(unreadable)
        return ready
    }

    /** What other apps have shared. */
    fun shared(): SharedInbox.Contents = inbox.contents().also {
        if (it.unreadable.isNotEmpty()) screen.sayUnreadable(it.unreadable)
    }

    /** The page has put these shares in a chat, or the user doesn't want them. */
    fun drop(shares: List<String>) = inbox.drop(shares)

    /** Opens or saves a file of the machine's. */
    suspend fun hand(path: String, name: String, ask: PageMessage.AboutFile): Status {
        if (!isInProject(path)) return Status.Failed
        // One after the other, so that a page can't fill the phone with them.
        return turn.withLock { handNow(path, name, ask) }
    }

    private suspend fun handNow(path: String, name: String, ask: PageMessage.AboutFile): Status {
        var file: LocalFile? = null
        // Another app may still be reading what was opened, so that stays until the next start.
        var isInUse = false
        return try {
            val place = LocalFile.place(name, files.folder)
            file = LocalFile(place, place.name, LocalFile.typeOf(place.name))
            phone.downloadFile(path, machine, place)
            when (ask) {
                PageMessage.AboutFile.Open -> {
                    isInUse = screen.open(file)
                    if (isInUse) Status.Done else Status.Failed
                }
                PageMessage.AboutFile.Save -> {
                    // Whoever has chosen a place gets the file, also if the page was loaded again by then.
                    val isSaved = withContext(NonCancellable) { screen.save(file) }
                    if (isSaved) Status.Done else Status.Cancelled
                }
            }
        } catch (_: TooLargeException) {
            Status.TooLarge
        } catch (_: IOException) {
            Status.Failed
        } catch (_: LinkException) {
            Status.Failed
        } finally {
            if (!isInUse) file?.delete()
        }
    }

    private companion object {
        /**
         * Whether it stays inside a project however the engine reads it. That takes `%2e` for a dot, a backslash
         * for a slash, and leaves out control characters.
         */
        fun isInProject(path: String): Boolean {
            val isPlain = path.length <= PageMessage.LONGEST_PATH && path.all { it in '!'..'~' && it != '\\' }
            if (!isPlain || !path.startsWith("/v1/projects/")) return false
            return path.substringBefore('?').substringBefore('#').split('/').none {
                try {
                    URLDecoder.decode(it, "UTF-8") in listOf(".", "..")
                } catch (_: IllegalArgumentException) {
                    true
                }
            }
        }
    }
}

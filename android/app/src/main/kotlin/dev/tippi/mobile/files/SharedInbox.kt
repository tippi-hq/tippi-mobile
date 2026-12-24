package dev.tippi.mobile.files

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.content.IntentCompat
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** What other apps have shared with tippi. It stays until the page has put it in a chat, or the app is closed. */
class SharedInbox(private val context: Context, private val scope: CoroutineScope, private val files: PickedFiles) {
    /** All that there is. Files that couldn't be read are only named, and only once. */
    class Contents(
        val shares: List<String>, val files: List<PhoneFile>, val text: String, val unreadable: List<String>,
        /** Something is still being made smaller. */
        val isWaiting: Boolean,
    )

    private class Share(val files: List<LocalFile>, val text: String, var unreadable: List<String>) {
        val id = UUID.randomUUID().toString()
    }

    private val ready = mutableListOf<Share>()
    private var preparing = 0

    /** They are made smaller one after the other, so that what was shared first comes first. */
    private var last: Job? = null

    /** Called when there is something new for the page to ask for. */
    var onChange: () -> Unit = {}

    /** Takes what another app shares. Copies all of it at once, because this app may not read it for long. */
    fun receive(intent: Intent) {
        val (uris, text) = try {
            contents(intent)
        } catch (_: RuntimeException) {
            // Any app can send one, with contents that can't be read.
            return
        }
        if (uris.isEmpty() && text.isEmpty()) return
        preparing += 1
        onChange()
        val before = last
        last = scope.launch {
            val unreadable = uris.drop(MOST_FILES).map(::shortNameOf).toMutableList()
            val copies = uris.take(MOST_FILES).mapNotNull { uri ->
                try {
                    context.copyIn(uri, files.folder)
                } catch (_: IOException) {
                    unreadable += shortNameOf(uri)
                    null
                }
            }
            before?.join()
            val smaller = copies.mapNotNull { copy ->
                try {
                    shrink(copy)
                } catch (_: IOException) {
                    unreadable += copy.name.take(LONGEST_NAME)
                    null
                }
            }
            ready += Share(smaller, text, unreadable)
            preparing -= 1
            onChange()
        }
    }

    private fun contents(intent: Intent): Pair<List<Uri>, String> {
        val uris = when (intent.action) {
            Intent.ACTION_SEND ->
                listOfNotNull(IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java))
            Intent.ACTION_SEND_MULTIPLE ->
                // Before Android 13 the list can hold anything.
                (IntentCompat.getParcelableArrayListExtra(intent, Intent.EXTRA_STREAM, Uri::class.java) as List<*>?)
                    .orEmpty().filterIsInstance<Uri>()
            else -> return emptyList<Uri>() to ""
        }
        val text = intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString().orEmpty()
        return uris to text.take(LONGEST_TEXT)
    }

    private fun shortNameOf(uri: Uri) = uri.lastPathSegment.orEmpty().substringAfterLast('/').take(LONGEST_NAME)

    private suspend fun shrink(copy: LocalFile): LocalFile {
        try {
            val smaller = copy.shrunk(files.folder, context)
            if (smaller !== copy) copy.delete()
            if (smaller.file.length() > PickedFiles.LARGEST) smaller.empty()
            return smaller
        } catch (failure: IOException) {
            copy.delete()
            throw failure
        }
    }

    fun contents(): Contents {
        val contents = Contents(
            ready.map { it.id }, ready.flatMap { it.files }.map { files.add(it, isKept = true) },
            ready.map { it.text }.filter { it.isNotEmpty() }.joinToString("\n\n"),
            ready.flatMap { it.unreadable }, isWaiting = preparing > 0)
        for (share in ready) share.unreadable = emptyList()
        return contents
    }

    /** Deletes these. The page has put them in a chat, or the user doesn't want them. */
    fun drop(shares: List<String>) {
        val dropped = ready.filter { it.id in shares }
        if (dropped.isEmpty()) return
        ready -= dropped.toSet()
        for (file in dropped.flatMap { it.files }) file.delete()
        if (ready.isNotEmpty()) onChange()
    }

    private companion object {
        /** As many as iOS lets the user share with tippi. */
        const val MOST_FILES = 20
        const val LONGEST_TEXT = 100_000
        const val LONGEST_NAME = 100
    }
}

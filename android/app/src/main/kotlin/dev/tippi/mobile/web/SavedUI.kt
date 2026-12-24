package dev.tippi.mobile.web

import dev.tippi.mobile.link.LinkError
import dev.tippi.mobile.link.LinkException
import dev.tippi.mobile.link.Primitives
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

/**
 * This phone's copy of one machine's web UI. Each file is checked whenever it is read, and one that is
 * missing is fetched from the machine.
 */
class SavedUI(private val folder: File, private val fetch: suspend (path: String) -> ByteArray) {
    /** Everything here runs on it, one step at a time, and away from the main thread. */
    private val queue = Dispatchers.IO.limitedParallelism(1)
    private val scope = CoroutineScope(SupervisorJob() + queue)
    private val files = folder.resolve("files")
    private val list = folder.resolve("list.json")

    /** The version the page runs. It stays the same until the page is opened again. */
    private var current: WebUI? = null

    /** Files on their way, so that the page and an update don't both fetch one. */
    private val fetching = mutableMapOf<String, Deferred<ByteArray>>()
    private val turns = Semaphore(FETCHES_AT_ONCE)

    /** Picks the version to open: the saved one, or the machine's if nothing is saved yet. */
    suspend fun open(): WebUI = withContext(queue) {
        (saved() ?: latest()).also { current = it }
    }

    /** Reads a file, from the machine if it isn't saved. */
    suspend fun content(file: WebUI.File): ByteArray = withContext(queue) {
        saved(file) ?: fetching[file.sha256]?.await() ?: run {
            // On its own, because others may wait for it when whoever asked first is gone.
            val underway = scope.async { fetchInTurn(file) }
            fetching[file.sha256] = underway
            try {
                underway.await()
            } finally {
                fetching -= file.sha256
            }
        }
    }

    /** Fetches what is new on the machine. The page gets it the next time it opens. */
    suspend fun update() = withContext(queue) {
        val version = latest()
        if (version == saved()) return@withContext
        // Before too, so that updates which never finish can't fill the phone.
        deleteUnused(version)
        // Not all of them, so that what the page asks for meanwhile gets its turn soon.
        val updates = Semaphore(UPDATES_AT_ONCE)
        coroutineScope {
            for (file in version.files.filter { saved(it) == null }) {
                launch { updates.withPermit { content(file) } }
            }
        }
        // Written last, so that a list on disk always means that all of its files are too.
        write(version.encoded()) { new ->
            val written = folder.resolve("list.new")
            written.writeBytes(new)
            if (!written.renameTo(list)) throw IOException()
        }
        deleteUnused(version)
    }

    private suspend fun fetchInTurn(file: WebUI.File): ByteArray = turns.withPermit {
        val content = try {
            fetch(file.path)
        } catch (failure: LinkException) {
            if (failure.error != LinkError.Closed) throw failure
            // The relay may have dropped a part of it, and the page doesn't ask for a file twice.
            fetch(file.path)
        }
        if (!isIntact(content, file)) throw LinkException(LinkError.Refused)
        write(content) { files.resolve(file.sha256).writeBytes(it) }
        content
    }

    private suspend fun latest(): WebUI =
        WebUI.parse(fetch(LIST_PATH))?.takeIf { it.isAcceptable } ?: throw LinkException(LinkError.Refused)

    private fun saved(): WebUI? = read(list)?.let(WebUI::parse)?.takeIf { it.isAcceptable }

    private fun saved(file: WebUI.File): ByteArray? =
        read(files.resolve(file.sha256))?.takeIf { isIntact(it, file) }

    /** Returns null if it can't be read, which is the same as not having it: the machine has another. */
    private fun read(file: File): ByteArray? = try {
        file.readBytes()
    } catch (_: IOException) {
        null
    }

    private fun write(content: ByteArray, work: (ByteArray) -> Unit) = try {
        files.mkdirs()
        work(content)
    } catch (_: IOException) {
        throw LinkException(LinkError.StorageFailed)
    }

    private fun deleteUnused(version: WebUI) {
        val used = listOfNotNull(version, saved(), current).flatMap { it.files }.map { it.sha256 }.toSet()
        for (file in files.listFiles().orEmpty()) {
            // One that stays only takes up space, and the next update tries again.
            if (file.name !in used) file.delete()
        }
    }

    companion object {
        const val LIST_PATH = "/v1/web-ui"

        /** The machine takes 32 requests at once, and the page needs some for itself. */
        private const val FETCHES_AT_ONCE = 8
        private const val UPDATES_AT_ONCE = 4

        private fun isIntact(content: ByteArray, file: WebUI.File) =
            content.size == file.size && Primitives.sha256(content).toHexString() == file.sha256
    }
}

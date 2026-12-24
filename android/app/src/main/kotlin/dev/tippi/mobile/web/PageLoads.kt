package dev.tippi.mobile.web

import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import dev.tippi.mobile.files.PickedFiles
import dev.tippi.mobile.link.DeviceID
import dev.tippi.mobile.link.LinkException
import dev.tippi.mobile.machines.Answer
import dev.tippi.mobile.machines.Phone
import dev.tippi.mobile.machines.Request
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull

/** What the web view loads by address: the page's own files, what the user picked for it, and images from the machine. */
class PageLoads(
    private val scope: CoroutineScope, private val machine: DeviceID, private val phone: Phone,
    private val saved: SavedUI, private val picked: PickedFiles,
) {
    /** The version whose files are shown. The web view asks for them on threads of its own. */
    @Volatile
    var version: WebUI? = null
    private val open: MutableSet<Channel<ByteArray>> = ConcurrentHashMap.newKeySet()
    private val waiting = AtomicInteger()

    @Volatile
    private var hasEnded = false

    /** Reads a file of the page, or returns null if it has no such file. Its content follows once it is there. */
    fun file(path: String, onFailure: () -> Unit): WebResourceResponse? {
        val version = version
        val file = version?.file(path) ?: return null
        val pieces = newPieces()
        scope.launch {
            try {
                pieces.trySend(saved.content(file))
                pieces.close()
            } catch (_: LinkException) {
                pieces.close(IOException())
                onFailure()
            }
        }
        val headers = mapOf(
            "content-type" to file.type, "content-security-policy" to version.policy,
            "x-content-type-options" to "nosniff", "cache-control" to "no-store",
            // Websites that a page takes images from needn't know where it is.
            "referrer-policy" to "no-referrer")
        return response(200, headers, pieces)
    }

    /** A file that the user picked, or null if there is none by that name. The page can read each only once. */
    fun picked(path: String): WebResourceResponse? {
        val content = picked.take(path) ?: return null
        // Whatever it is, it must never run as part of the page. The page knows its type already.
        val headers = mapOf("x-content-type-options" to "nosniff", "cache-control" to "no-store")
        // An older web view goes by this type, and would guess if only the headers said it.
        return WebResourceResponse("application/octet-stream", null, 200, "OK", headers, content)
    }

    /** Images and other files that agents made, as they come from the machine. Waits until it answers. */
    fun fromMachine(request: WebResourceRequest): WebResourceResponse {
        if (waiting.incrementAndGet() > MOST_WAITING) {
            waiting.decrementAndGet()
            return nothing(429)
        }
        try {
            return answer(request)
        } finally {
            waiting.decrementAndGet()
        }
    }

    private fun answer(request: WebResourceRequest): WebResourceResponse {
        val query = request.url.encodedQuery?.let { "?$it" }.orEmpty()
        val range = request.requestHeaders.entries.find { it.key.equals("range", ignoreCase = true) }?.value
        val started = CompletableDeferred<Answer.Started?>()
        val pieces = newPieces()
        // Also when the web view has lost interest, which it says on a thread of its own.
        val asked = CompletableDeferred<String>()
        pieces.invokeOnClose {
            open -= pieces
            started.complete(null)
            scope.launch { phone.cancel(asked.await()) }
        }
        scope.launch {
            var size = 0
            val id = phone.ask(
                Request(
                    request.url.encodedPath + query,
                    headers = if (range == null) emptyMap() else mapOf("range" to range)),
                machine,
            ) { answer ->
                when (answer) {
                    is Answer.Started -> started.complete(answer)
                    is Answer.Content -> {
                        size += answer.content.size
                        // It waits here until the web view takes it, which a page can put off for good.
                        if (size > LARGEST_ANSWER) pieces.close(IOException()) else pieces.trySend(answer.content)
                    }
                    Answer.Ended -> pieces.close()
                    Answer.Lost -> pieces.close(IOException())
                }
            }
            asked.complete(id)
        }
        val answer = runBlocking { withTimeoutOrNull(START_LIMIT) { started.await() } }
        // The web view throws on any other status.
        if (answer == null || answer.status !in 200..299 && answer.status !in 400..599) {
            pieces.cancel()
            return nothing(502)
        }
        return response(answer.status, answer.headers, pieces)
    }

    /** Ends whatever is still loading, because the page is gone. */
    fun end() {
        hasEnded = true
        for (pieces in open) pieces.close(IOException())
        open.clear()
    }

    private fun newPieces() = Channel<ByteArray>(Channel.UNLIMITED).also {
        open += it
        // The web view can still ask while the page closes.
        if (hasEnded) it.close(IOException())
    }

    private fun response(status: Int, headers: Map<String, String>, pieces: Channel<ByteArray>) =
        WebResourceResponse(
            null, null, status, if (status < 400) "OK" else "Error", headers, PieceStream(pieces))

    companion object {
        /** Whoever waits holds one of the web view's threads, and the page's own files need those too. */
        private val START_LIMIT = 15.seconds
        private const val MOST_WAITING = 24
        private const val LARGEST_ANSWER = 10 * 1024 * 1024

        /** An answer without content. */
        fun nothing(status: Int) =
            WebResourceResponse(null, null, status, "Nothing", emptyMap(), ByteArray(0).inputStream())
    }
}

/** Content that is read as it arrives. It fails if the rest won't come, so nobody takes a part for the whole. */
private class PieceStream(private val pieces: Channel<ByteArray>) : InputStream() {
    private var piece = ByteArray(0)
    private var position = 0

    override fun read(into: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        while (position == piece.size) {
            val next = runBlocking { pieces.receiveCatching() }
            next.exceptionOrNull()?.let { throw IOException(it) }
            piece = next.getOrNull() ?: return -1
            position = 0
        }
        val count = minOf(length, piece.size - position)
        piece.copyInto(into, offset, position, position + count)
        position += count
        return count
    }

    override fun read(): Int {
        val one = ByteArray(1)
        return if (read(one, 0, 1) < 0) -1 else one[0].toUByte().toInt()
    }

    /**
     * For a range, the web view skips to its start by itself. But the machine has already left out what
     * comes before, or else it says so with its status.
     */
    override fun skip(count: Long) = count

    override fun close() = pieces.cancel()
}

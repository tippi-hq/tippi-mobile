package dev.tippi.mobile.web

import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import dev.tippi.mobile.link.DeviceID
import dev.tippi.mobile.link.LinkException
import dev.tippi.mobile.machines.Answer
import dev.tippi.mobile.machines.Phone
import dev.tippi.mobile.machines.Request
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull

/** What the web view loads by address: the files of the page, and images from the machine. */
class PageLoads(
    private val scope: CoroutineScope, private val machine: DeviceID, private val phone: Phone,
    private val saved: SavedUI,
) {
    /** The version whose files are shown. The web view asks for them on threads of its own. */
    @Volatile
    var version: WebUI? = null
    private val open: MutableSet<Channel<ByteArray>> = ConcurrentHashMap.newKeySet()

    /** Reads a file of the page. Its content follows once it is there. */
    fun file(path: String, onFailure: () -> Unit): WebResourceResponse {
        val version = version
        val file = version?.file(path) ?: return nothing(404)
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
            "x-content-type-options" to "nosniff", "cache-control" to "no-store")
        return response(200, headers, pieces)
    }

    /** Images and other files that agents made, as they come from the machine. Waits until it answers. */
    fun fromMachine(request: WebResourceRequest): WebResourceResponse {
        val query = request.url.encodedQuery?.let { "?$it" }.orEmpty()
        val range = request.requestHeaders.entries.find { it.key.equals("range", ignoreCase = true) }?.value
        val started = CompletableDeferred<Answer.Started?>()
        val pieces = newPieces()
        scope.launch {
            val id = phone.ask(
                Request(
                    request.url.encodedPath + query,
                    headers = if (range == null) emptyMap() else mapOf("range" to range)),
                machine,
            ) { answer ->
                when (answer) {
                    is Answer.Started -> started.complete(answer)
                    is Answer.Content -> pieces.trySend(answer.content)
                    Answer.Ended -> pieces.close()
                    Answer.Lost -> pieces.close(IOException())
                }
            }
            // Also when the web view has lost interest, which it says on a thread of its own.
            pieces.invokeOnClose {
                open -= pieces
                started.complete(null)
                scope.launch { phone.cancel(id) }
            }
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
        for (pieces in open) pieces.close(IOException())
        open.clear()
    }

    private fun newPieces() = Channel<ByteArray>(Channel.UNLIMITED).also { open += it }

    private fun response(status: Int, headers: Map<String, String>, pieces: Channel<ByteArray>) =
        WebResourceResponse(
            null, null, status, if (status < 400) "OK" else "Error", headers, PieceStream(pieces))

    companion object {
        /** Whoever waits holds one of the web view's threads. */
        private val START_LIMIT = 45.seconds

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

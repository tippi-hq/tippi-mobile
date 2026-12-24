package dev.tippi.mobile.machines

import dev.tippi.mobile.link.DeviceID
import dev.tippi.mobile.link.DeviceLink
import dev.tippi.mobile.link.LinkError
import dev.tippi.mobile.link.LinkException
import dev.tippi.mobile.link.Pending
import dev.tippi.mobile.link.Primitives
import dev.tippi.mobile.link.base64URL
import dev.tippi.mobile.link.finished
import java.io.ByteArrayOutputStream
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** An HTTP request in all but its wrapping. */
class Request(
    val path: String,
    val method: String = "GET",
    val headers: Map<String, String> = emptyMap(),
    val content: ByteArray = ByteArray(0),
)

/** What a machine answers, bit by bit. It ends with [Ended] or [Lost]. */
sealed interface Answer {
    data class Started(val status: Int, val headers: Map<String, String>) : Answer
    class Content(val content: ByteArray) : Answer
    data object Ended : Answer

    /** The connection went, or the machine gave up. What came before may be cut short. */
    data object Lost : Answer
}

/** What this phone has asked its machines for, and hasn't been answered in full. */
class Requests(
    private val scope: CoroutineScope,
    /** A machine says something every 30 seconds, even if there is no news. */
    private val silenceLimit: Duration = 45.seconds,
) {
    private class Open(val machine: DeviceID, val onAnswer: (Answer) -> Unit) {
        /** How many parts of the answer have come. */
        var parts = 0

        /** Runs out when an answer that has started stays silent. */
        var silence: Job? = null
    }

    private val open = mutableMapOf<String, Open>()

    /** Asks a machine for something. Returns the request's ID, to cancel it with. */
    fun ask(
        request: Request, machine: DeviceID, connect: suspend () -> DeviceLink, onAnswer: (Answer) -> Unit,
    ): String {
        val id = Primitives.random(16).base64URL
        open[id] = Open(machine, onAnswer)
        scope.launch {
            try {
                val link = connect()
                for (message in messages(request, id)) {
                    // Cancelled in the meantime.
                    if (id !in open) return@launch
                    link.send(message.encoded(), machine)
                }
            } catch (failure: LinkException) {
                val isGone = failure.error == LinkError.Offline || failure.error == LinkError.SessionLost
                // The machine is gone or has restarted, so the rest won't be answered either.
                if (isGone) lose(machine) else end(id, Answer.Lost)
            }
        }
        return id
    }

    /** Returns the machine that may still be working on it. */
    fun cancel(id: String): DeviceID? = close(id)?.machine

    /** Takes an answer. Returns false if nobody waits for it, or not any more, so the machine can stop. */
    fun receive(message: Message, from: DeviceID): Boolean {
        when (message) {
            is Message.Response -> {
                // Only the machine that was asked may answer, and only once.
                val request = open[message.id]?.takeIf { it.machine == from && it.parts == 0 } ?: return false
                request.onAnswer(Answer.Started(message.status, message.headers))
                take(message.part, message.id)
            }
            is Message.Next -> {
                val request = open[message.id]?.takeIf { it.machine == from } ?: return false
                // The relay can drop messages, and an answer with a hole must not pass for a whole one.
                if (request.parts == 0 || message.number != request.parts) {
                    end(message.id, Answer.Lost)
                    return false
                }
                take(message.part, message.id)
            }
            is Message.Cancel -> if (open[message.id]?.machine == from) end(message.id, Answer.Lost)
            is Message.Name, is Message.Request -> Unit
        }
        return true
    }

    /** Gives up on everything asked of one machine, or of all. */
    fun lose(machine: DeviceID? = null) {
        val lost = open.filterValues { machine == null || it.machine == machine }
        for (id in lost.keys) end(id, Answer.Lost)
    }

    private fun take(part: Message.Part, id: String) {
        val request = open[id] ?: return
        request.parts += 1
        if (part.content.isNotEmpty()) request.onAnswer(Answer.Content(part.content))
        // It may have been cancelled because of that content.
        if (id !in open) return
        if (!part.more) return end(id, Answer.Ended)
        request.silence?.cancel()
        request.silence = scope.launch {
            delay(silenceLimit)
            // The machine is gone, so nothing else it was asked for will come either.
            lose(request.machine)
        }
    }

    private fun end(id: String, answer: Answer) {
        close(id)?.onAnswer?.invoke(answer)
    }

    private fun close(id: String) = open.remove(id)?.also { it.silence?.cancel() }

    private companion object {
        /** As base64, and even if it doesn't shrink, this leaves room for the headers in a 64 KB message. */
        const val PART_LENGTH = 42_000

        fun messages(request: Request, id: String): List<Message> {
            val content = request.content
            return (0 until maxOf(content.size, 1) step PART_LENGTH).mapIndexed { number, start ->
                val end = minOf(start + PART_LENGTH, content.size)
                val part = Message.Part(content.copyOfRange(start, end), more = end < content.size)
                if (number > 0) Message.Next(id, number, part)
                else Message.Request(id, request.method, request.path, request.headers, part)
            }
        }
    }
}

private const val LARGEST_ANSWER = 10 * 1024 * 1024

/** An answer that has come in full, and is a success. */
class WholeAnswer(val headers: Map<String, String>, val content: ByteArray)

suspend fun Phone.download(path: String, from: DeviceID, patience: Duration = 45.seconds): ByteArray =
    fetch(Request(path), from, patience)

/** The content of an answer, as [answer] reads it. */
suspend fun Phone.fetch(
    request: Request, from: DeviceID, patience: Duration = 45.seconds, limit: Duration? = null,
    largest: Int = LARGEST_ANSWER,
): ByteArray = answer(request, from, patience, limit, largest).content

/**
 * Reads one whole answer. Gives up when nothing of it comes for a while, or if it isn't a success. With a
 * [limit], all of it has to be there by then.
 */
suspend fun Phone.answer(
    request: Request, from: DeviceID, patience: Duration = 45.seconds, limit: Duration? = null,
    largest: Int = LARGEST_ANSWER,
): WholeAnswer = coroutineScope {
    val content = ByteArrayOutputStream()
    var headers = emptyMap<String, String>()
    var id: String? = null
    try {
        finished { completion ->
            val download = Pending(this, completion)
            download.expire(limit ?: patience)
            fun renew() {
                if (limit == null) download.expire(patience)
            }
            id = ask(request, from) { answer ->
                when (answer) {
                    is Answer.Started ->
                        if (answer.status in 200..299) {
                            headers = answer.headers
                            renew()
                        } else download.end(LinkError.Refused)
                    is Answer.Content -> {
                        content.write(answer.content)
                        if (content.size() > largest) download.end(LinkError.Refused) else renew()
                    }
                    Answer.Ended -> download.end(null)
                    Answer.Lost -> download.end(LinkError.Closed)
                }
            }
        }
    } finally {
        // Nobody waits for the rest, if there is any.
        id?.let(::cancel)
        // Something that came after the end may have started the clock again.
        coroutineContext.cancelChildren()
    }
    WholeAnswer(headers, content.toByteArray())
}

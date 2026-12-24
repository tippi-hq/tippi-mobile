package dev.tippi.mobile.files

import dev.tippi.mobile.link.DeviceID
import dev.tippi.mobile.link.LinkError
import dev.tippi.mobile.link.LinkException
import dev.tippi.mobile.machines.Phone
import dev.tippi.mobile.machines.Request
import dev.tippi.mobile.machines.WholeAnswer
import dev.tippi.mobile.machines.answer
import java.io.File
import java.io.IOException
import java.io.OutputStream
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

class TooLargeException : IOException()

private const val PIECE = 5 * 1024 * 1024
private const val TRIES = 3

/** `bytes 0-99/1234` */
private val CONTENT_RANGE = Regex("""bytes (\d{1,18})-\d+/(\d{1,18})""")

/** Fetches a file in pieces, so that a lost connection costs no more than one of them. */
suspend fun Phone.downloadFile(path: String, from: DeviceID, to: File, pause: Duration = 1.seconds) {
    withContext(Dispatchers.IO) { to.outputStream() }.use { file -> download(path, from, file, pause) }
}

private suspend fun Phone.download(path: String, from: DeviceID, file: OutputStream, pause: Duration) {
    var size: Long? = null
    var written = 0L
    do {
        val range = mapOf("range" to "bytes=$written-${written + PIECE - 1}")
        val answer = patiently(Request(path, headers = range), from, pause)
        // Null from an engine that sent all of it at once.
        val part = answer.headers["content-range"]?.let {
            CONTENT_RANGE.matchEntire(it)?.groupValues ?: throw LinkException(LinkError.Refused)
        }
        val whole = part?.get(2)?.toLong() ?: answer.content.size.toLong()
        if (whole > PickedFiles.LARGEST) throw TooLargeException()
        // Otherwise the file has changed, or this is not what was asked for.
        val isNext = (part?.get(1)?.toLong() ?: 0L) == written && (size ?: whole) == whole
        if (!isNext || part != null && answer.content.isEmpty()) throw LinkException(LinkError.Refused)
        withContext(Dispatchers.IO) { file.write(answer.content) }
        written += answer.content.size
        size = whole
        if (written > whole) throw LinkException(LinkError.Refused)
    } while (written < whole)
}

private suspend fun Phone.patiently(request: Request, from: DeviceID, pause: Duration): WholeAnswer {
    repeat(TRIES - 1) {
        try {
            return answer(request, from)
        } catch (failure: LinkException) {
            if (failure.error != LinkError.Closed && failure.error != LinkError.Timeout) throw failure
        }
        delay(pause)
    }
    return answer(request, from)
}

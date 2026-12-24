package dev.tippi.mobile.link

import kotlin.coroutines.resume
import kotlin.time.Duration
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine

/** How something ended: null if it went well. */
typealias Completion = (LinkError?) -> Unit

/** Something this phone waits for, which ends once: well, with an error or with a timeout. */
class Pending(private val scope: CoroutineScope, completion: Completion) {
    private var completion: Completion? = completion
    private var timer: Job? = null

    fun expire(limit: Duration) {
        timer?.cancel()
        timer = scope.launch {
            delay(limit)
            end(LinkError.Timeout)
        }
    }

    fun end(error: LinkError?) {
        // Cleared first, because the completion may lead back here.
        val completion = completion
        this.completion = null
        timer?.cancel()
        completion?.invoke(error)
    }
}

/** Waits for work that reports back through a completion. Throws if it ends with an error. */
suspend fun finished(start: (Completion) -> Unit) {
    val error = suspendCancellableCoroutine { waiting ->
        start { if (waiting.isActive) waiting.resume(it) }
    }
    if (error != null) throw LinkException(error)
}

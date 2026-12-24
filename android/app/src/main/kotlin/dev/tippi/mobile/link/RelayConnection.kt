package dev.tippi.mobile.link

import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.DurationUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield

/** The WebSocket underneath a relay connection. */
interface Socket {
    fun send(text: String)

    /** Returns the next message, or null once the socket is closed. */
    suspend fun receive(): String?

    fun close()
}

/** One signed-in connection to the relay. It doesn't reconnect: the app opens a new one. */
class RelayConnection private constructor(
    private val scope: CoroutineScope,
    private val socket: Socket,
    private val handlers: Handlers,
) {
    interface Handlers {
        fun onMessage(from: DeviceID, payload: ByteArray)
        fun onUnpaired(peer: DeviceID)
        fun onClosed()
    }

    private class Waiting(val pending: Pending) {
        /** Only `find` is answered with a device. */
        var found: DeviceID? = null
    }

    var isClosed = false
        private set
    private var nextID = 0

    /** Requests waiting for the relay's answer. */
    private val waiting = mutableMapOf<Int, Waiting>()
    private val queue = ArrayDeque<Pair<Int, String>>()

    // The sign-in message has already used one.
    private var allowance = BURST - 1
    private var allowanceSetAt = now()
    private var flushing: Job? = null
    private var pinging: Job? = null
    private var heardPong = true

    /** Sends a request. Requests go out in the order they are made. */
    fun request(frame: RelayFrame, completion: (LinkError?, DeviceID?) -> Unit) {
        if (isClosed) return completion(LinkError.Closed, null)
        if (queue.size >= QUEUE_LIMIT) return completion(LinkError.Busy, null)
        val id = nextID++
        waiting[id] = Waiting(Pending(scope) { error ->
            val found = waiting.remove(id)?.found
            completion(error, found)
        })
        queue += id to frame.withID(id).encoded()
        flush()
    }

    fun close() {
        if (isClosed) return
        isClosed = true
        socket.close()
        pinging?.cancel()
        flushing?.cancel()
        queue.clear()
        for (request in waiting.values.toList()) request.pending.end(LinkError.Closed)
        handlers.onClosed()
    }

    /** Starts listening. Only once whoever handles what the relay says is ready for it. */
    fun start() {
        scope.launch {
            while (true) {
                receive(socket.receive() ?: break)
                // A relay that sends without end must not keep the main thread from the screen.
                yield()
            }
            close()
        }
        pinging = scope.launch {
            while (true) {
                delay(PING_INTERVAL)
                if (!heardPong) break
                heardPong = false
                socket.send("ping")
            }
            close()
        }
    }

    private fun receive(text: String) {
        if (isClosed) return
        if (text == "pong") {
            heardPong = true
            return
        }
        // Anything else means the relay is broken or hostile, so nothing it says can be relied on.
        val frame = RelayFrame.parse(text)
        if (frame == null || !handle(frame)) close()
    }

    /** Returns false if the frame isn't one that a relay sends. */
    private fun handle(frame: RelayFrame): Boolean {
        when (frame.type) {
            "ok" -> waiting[frame.id ?: return false]?.pending?.end(null)
            "found" -> {
                val request = waiting[frame.id ?: return false]
                request?.found = frame.device("host") ?: return false
                request?.pending?.end(null)
            }
            "error" -> {
                val code = frame["code"] ?: return false
                val error = LinkError.entries.find { it.code == code } ?: LinkError.Refused
                waiting[frame.id ?: return false]?.pending?.end(error)
            }
            "message" -> handlers.onMessage(
                frame.device("from") ?: return false,
                frame["payload"]?.fromBase64URL() ?: return false)
            "unpaired" -> handlers.onUnpaired(frame.device("peer") ?: return false)
            // Someone used this device's code. This phone never shows one, so there is nothing to do.
            "joined" -> Unit
            else -> return false
        }
        return true
    }

    /** Sends what is queued, no faster than the relay allows. */
    private fun flush() {
        if (flushing?.isActive == true) return
        val now = now()
        val earned = (now - allowanceSetAt).toDouble(DurationUnit.SECONDS) * PER_SECOND
        allowance = minOf(BURST, allowance + earned)
        allowanceSetAt = now
        while (allowance >= 1) {
            val (id, text) = queue.removeFirstOrNull() ?: return
            allowance -= 1
            socket.send(text)
            // Counted from here, so waiting for a turn doesn't use up the relay's time to answer.
            waiting[id]?.pending?.expire(ANSWER_LIMIT)
        }
        if (queue.isEmpty()) return
        flushing = scope.launch {
            delay(25.milliseconds)
            flushing = null
            flush()
        }
    }

    companion object {
        /**
         * Well under the relay's limit, because a slow network can hold messages back and then deliver
         * them all at once.
         */
        private const val BURST = 100.0
        private const val PER_SECOND = 40.0
        private val ANSWER_LIMIT: Duration = 15.seconds
        private val PING_INTERVAL: Duration = 30.seconds

        /**
         * More than an honest relay ever causes. Each stray message is answered, so it could fill the
         * memory.
         */
        private const val QUEUE_LIMIT = 1000

        /** Signs in over a new socket, which proves which device this is. */
        suspend fun open(
            scope: CoroutineScope, relay: RelayAddress, identity: Identity, socket: Socket, handlers: Handlers,
        ): RelayConnection {
            val isIn = try {
                withTimeoutOrNull(ANSWER_LIMIT) { signIn(relay, identity, socket) }
                    ?: throw LinkException(LinkError.Timeout)
            } catch (failure: Exception) {
                socket.close()
                throw failure
            }
            if (!isIn) {
                socket.close()
                throw LinkException(LinkError.SignInFailed)
            }
            return RelayConnection(scope, socket, handlers)
        }

        private suspend fun signIn(relay: RelayAddress, identity: Identity, socket: Socket): Boolean {
            val challenge = socket.receive()?.let(RelayFrame::parse) ?: return false
            val nonce = challenge["nonce"]?.fromBase64URL() ?: return false
            if (challenge.type != "challenge" || nonce.size != 32) return false
            val signature = identity.signIn(relay.host, nonce)
            socket.send(
                RelayFrame(
                    "auth", "publicKey" to identity.publicKey.base64URL,
                    "signature" to signature.base64URL).encoded())
            return socket.receive()?.let(RelayFrame::parse)?.type == "ready"
        }
    }
}

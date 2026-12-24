package dev.tippi.mobile.link

import kotlinx.coroutines.channels.Channel

typealias Answer = (frame: RelayFrame, relay: FakeRelay) -> Unit

/**
 * A relay that signs any device in, then answers each request however the test likes. One that [isSilent]
 * lets nobody in until it is told to.
 */
class FakeRelay(isSilent: Boolean = false, private val answer: Answer) : Socket {
    val frames = mutableListOf<RelayFrame>()
    var isClosed = false
        private set
    var hasSignedIn = false
        private set
    private val messages = Channel<String>(Channel.UNLIMITED)

    init {
        if (!isSilent) letIn()
    }

    fun letIn() = tell(RelayFrame("challenge", "nonce" to ByteArray(32).base64URL))

    fun tell(frame: RelayFrame) = tell(frame.encoded())

    fun tell(text: String) {
        messages.trySend(text)
    }

    fun ok(frame: RelayFrame) = tell(RelayFrame("ok", frame.id))

    fun refuse(frame: RelayFrame, code: String) =
        tell(RelayFrame("error", frame.id, mapOf("code" to code)))

    /** Hands the phone something another device sent. */
    fun pass(envelope: Envelope, from: DeviceID) =
        tell(RelayFrame("message", "from" to from.text, "payload" to envelope.bytes.base64URL))

    fun count(type: String) = frames.count { it.type == type }

    override fun send(text: String) {
        val frame = RelayFrame.parse(text) ?: return
        if (frame.type == "auth") {
            hasSignedIn = true
            return tell(RelayFrame("ready"))
        }
        frames += frame
        answer(frame, this)
    }

    override suspend fun receive() = messages.receiveCatching().getOrNull()

    override fun close() {
        isClosed = true
        messages.close()
    }

    companion object {
        val stranger = someone().deviceID
    }
}

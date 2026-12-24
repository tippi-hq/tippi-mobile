package dev.tippi.mobile.link

import dev.tippi.mobile.machines.Message

/** A machine that shows a code and really pairs, with the relay's part of it included. */
class FakeMachine {
    private val identity = someone()
    val id get() = identity.deviceID
    var isPaired = false
        private set

    /** Messages it has decrypted. */
    val received = mutableListOf<Message?>()

    /** What it says back to a message, once that has arrived. */
    var reply: (Message) -> List<Message> = { emptyList() }

    /** The secret for connecting again, once paired. */
    var pairSecret: ByteArray? = null
        private set

    /** Never the same one twice, because the app remembers the codes it has tried. */
    val typedCode = String(CharArray(10) { ('A'..'Z').random() })

    /** Shared through the code. A typed one takes an exchange first. */
    private var codeSecret = Primitives.random(32)
    private var responder: Responder? = null
    private var isPairing = false
    private var session: Session? = null

    fun link(relay: String = "relay.example.com") =
        "tippi://pair?v=1&relay=wss%3A%2F%2F$relay&host=${id.text}&secret=${codeSecret.base64URL}"

    fun code(relay: String = "relay.example.com") = requireNotNull(ScannedCode.parse(link(relay)))

    /** Answers a frame that the phone sent to the relay. */
    fun answer(frame: RelayFrame, relay: FakeRelay, phone: DeviceID) {
        when (frame.type) {
            "join" -> isPaired = true
            "find" -> {
                isPaired = true
                return relay.tell(RelayFrame("found", frame.id, mapOf("host" to id.text)))
            }
            "unpair" -> if (frame.device("peer") == id) isPaired = false
            "send" -> {
                val envelope = frame["payload"]?.fromBase64URL()?.let(Envelope::parse)
                if (!isPaired || frame.device("to") != id || envelope == null) {
                    return relay.refuse(frame, "not_paired")
                }
                relay.ok(frame)
                val count = received.size
                answer(envelope, phone)?.let { relay.pass(it, id) }
                if (received.size > count) received.last()?.let(reply)?.forEach { say(it, relay) }
                return
            }
        }
        relay.ok(frame)
    }

    fun say(message: Message, relay: FakeRelay) {
        val record = Record(Record.Type.Message, Primitives.random(16), message.encoded())
        session?.seal(Envelope.Kind.Record, record.bytes)?.let { relay.pass(it, id) }
    }

    private fun answer(envelope: Envelope, phone: DeviceID): Envelope? = when (envelope.kind) {
        Envelope.Kind.CodeStart -> answerCode(envelope, phone)
        Envelope.Kind.Hello -> {
            val purpose = Purpose.of(envelope)
            isPairing = purpose == Purpose.Pairing
            val secret = if (isPairing) codeSecret else pairSecret
            responder = if (purpose == null || secret == null) null
            else Responder.answer(HandshakeContext(identity, phone, purpose, secret), envelope)
            responder?.reply
        }
        Envelope.Kind.Finish -> responder?.complete(envelope)?.let { (established, welcome) ->
            session = established.session
            if (isPairing) pairSecret = established.pairSecret
            welcome
        }
        Envelope.Kind.Record -> {
            val session = session
            val record = session?.open(envelope)?.let(Record::parse)
            if (record?.type == Record.Type.Message) {
                received += Message.parse(record.content)
                session.seal(
                    Envelope.Kind.Record, Record(Record.Type.Receipt, record.messageID).bytes)
            } else null
        }
        else -> null
    }

    /** The other half of the app's [CodeExchange]. */
    private fun answerCode(start: Envelope, phone: DeviceID): Envelope? {
        val scalar = Primitives.random(32).also { it[31] = (it[31].toInt() and 0x0f).toByte() }
        val code = requireNotNull(TypedCode.parse(typedCode))
        val own = CodeExchange.of(code, phone, id, start.sessionID, scalar)?.start?.body ?: return null
        val point = Primitives.multiply(start.body, scalar) ?: return null
        val key = Primitives.sha512(
            withLengths("CPaceRistretto255_ISK".encodeToByteArray(), start.sessionID, point) +
                withLengths(start.body, ByteArray(0), own, ByteArray(0)))
        codeSecret = Primitives.derive("tippi v2 code secret", key)
        val check = Primitives.derive("tippi v2 code check", key)
        return Envelope(Envelope.Kind.CodeAnswer, start.sessionID, own + check)
    }

    private fun withLengths(vararg parts: ByteArray) =
        parts.fold(ByteArray(0)) { joined, part -> joined + part.size.toByte() + part }
}

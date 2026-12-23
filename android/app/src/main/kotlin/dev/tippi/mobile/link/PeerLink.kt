package dev.tippi.mobile.link

import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineScope

/**
 * The encrypted link to one other device: agrees keys, renews them, and carries messages.
 *
 * It runs on the main thread, with nothing awaited halfway, so no message can arrive between two steps
 * that belong together.
 */
class PeerLink(
    private val scope: CoroutineScope,
    private val identity: Identity,
    private val peer: DeviceID,
    private val handlers: Handlers,
) {
    interface Handlers {
        /** The secret shared with this peer for this purpose, or null if there is none. */
        fun secret(purpose: Purpose): ByteArray?

        /** Hands an envelope to the relay, and says later whether the relay passed it on. */
        fun transmit(envelope: Envelope, completion: Completion)

        /** Saves a new pairing before it is used. If that throws, the pairing fails too. */
        fun paired(pairSecret: ByteArray)

        /** Handles a message. The peer is told it arrived only once [done] is called. */
        fun received(message: ByteArray, done: () -> Unit)
    }

    /** A handshake this phone wants, and everyone waiting for it. */
    private class Connecting(val purpose: Purpose, var waiting: List<Completion>) {
        var initiator: Initiator? = null

        /** The peer is starting one too, and theirs is the one that counts. */
        var hasYielded = false
        var timer: Pending? = null
    }

    private class Receipt(val session: Session, val pending: Pending)

    private var current: Session? = null
    private var previous: Session? = null
    private var previousTimer: Pending? = null
    private var responder: Responder? = null
    private var connecting: Connecting? = null

    /** By message ID, as text, because arrays with the same bytes don't count as equal. */
    private val receipts = mutableMapOf<String, Receipt>()

    /** Sends one message. It completes once the other device has decrypted and handled it. */
    fun send(message: ByteArray, completion: Completion) {
        if (message.size > Record.MAX_CONTENT) return completion(LinkError.TooLarge)
        current?.takeUnless { it.isWornOut() }?.let { return send(message, it, completion) }
        connect(Purpose.Session) { error ->
            val current = current
            when {
                error != null -> completion(error)
                current == null -> completion(LinkError.SessionLost)
                else -> send(message, current, completion)
            }
        }
    }

    /** Agrees new keys with the peer. Calls made while that is under way share its result. */
    fun connect(purpose: Purpose, completion: Completion) {
        // Pairing leaves a session behind too, so it also serves anyone who only wants a session.
        connecting?.takeIf { it.purpose == Purpose.Pairing || purpose == Purpose.Session }?.let {
            it.waiting += completion
            return
        }
        val new = Connecting(purpose, connecting?.waiting.orEmpty() + completion)
        connecting?.waiting = emptyList()
        connecting = new
        new.timer = Pending(scope) { error -> if (error != null) end(new, error) }
        new.timer?.expire(HANDSHAKE_LIMIT)

        val secret = handlers.secret(purpose) ?: return end(new, LinkError.NotPaired)
        val initiator = Initiator(context(purpose, secret))
        new.initiator = initiator
        handlers.transmit(initiator.hello) { error -> if (error != null) end(new, error) }
    }

    /** Takes an envelope the relay says came from this peer. Anything that doesn't check out is dropped. */
    fun receive(envelope: Envelope) = when (envelope.kind) {
        Envelope.Kind.Hello -> onHello(envelope)
        Envelope.Kind.Reply -> onReply(envelope)
        Envelope.Kind.Finish -> onFinish(envelope)
        Envelope.Kind.Welcome -> onWelcome(envelope)
        Envelope.Kind.Record -> onRecord(envelope)
        Envelope.Kind.Reset -> onReset(envelope.sessionID)
        Envelope.Kind.CodeStart, Envelope.Kind.CodeAnswer -> Unit
    }

    /** Ends the link and gives up on everything still waiting. */
    fun dispose(error: LinkError) {
        current = null
        previous = null
        previousTimer?.end(null)
        responder = null
        connecting?.let { end(it, error) }
        for (receipt in receipts.values.toList()) receipt.pending.end(error)
    }

    // The handshake

    private fun onHello(hello: Envelope) {
        // Only the device that scanned or typed a code starts a pairing, and that is always this phone.
        if (Purpose.of(hello) != Purpose.Session || prefersOwn()) return
        val secret = handlers.secret(Purpose.Session) ?: return
        val responder = Responder.answer(context(Purpose.Session, secret), hello) ?: return
        connecting?.hasYielded = true
        connecting?.initiator = null
        this.responder = responder
        handlers.transmit(responder.reply) {}
    }

    /**
     * Settles which handshake counts when both devices start one. Both must reach the same answer:
     * pairing beats a session, and otherwise the lower ID's counts.
     */
    private fun prefersOwn(): Boolean {
        val connecting = connecting?.takeUnless { it.hasYielded } ?: return false
        return connecting.initiator?.established != null || connecting.purpose == Purpose.Pairing ||
            identity.deviceID.text < peer.text
    }

    private fun onReply(reply: Envelope) {
        val connecting = connecting ?: return
        val initiator = connecting.initiator ?: return
        if (!initiator.sessionID.contentEquals(reply.sessionID)) return
        val finish = initiator.finish(reply) ?: return
        handlers.transmit(finish) { error -> if (error != null) end(connecting, error) }
    }

    private fun onFinish(finish: Envelope) {
        val responder = responder ?: return
        if (!responder.reply.sessionID.contentEquals(finish.sessionID)) return
        val (established, welcome) = responder.complete(finish) ?: return
        this.responder = null
        // Sent before anything can use the session, or a record could overtake it.
        handlers.transmit(welcome) {}
        adopt(established.session, Purpose.Session)
    }

    private fun onWelcome(welcome: Envelope) {
        val connecting = connecting ?: return
        val initiator = connecting.initiator ?: return
        if (!initiator.sessionID.contentEquals(welcome.sessionID)) return
        val established = initiator.complete(welcome) ?: return
        if (connecting.purpose == Purpose.Pairing) {
            try {
                handlers.paired(established.pairSecret)
            } catch (failure: LinkException) {
                return end(connecting, failure.error)
            }
        }
        adopt(established.session, connecting.purpose)
    }

    private fun adopt(session: Session, purpose: Purpose) {
        previous = current
        current = session
        previousTimer?.end(null)
        previousTimer = Pending(scope) { error -> if (error != null) previous = null }
        previousTimer?.expire(PREVIOUS_LIMIT)
        // A plain session isn't what someone waiting to pair asked for.
        connecting?.takeIf { purpose == Purpose.Pairing || it.purpose == Purpose.Session }
            ?.let { end(it, null) }
    }

    private fun end(ended: Connecting, error: LinkError?) {
        // Emptied first, because whoever hears of it may start something new here.
        if (connecting === ended) connecting = null
        val waiting = ended.waiting
        ended.waiting = emptyList()
        ended.timer?.end(null)
        for (completion in waiting) completion(error)
    }

    private fun context(purpose: Purpose, secret: ByteArray) =
        HandshakeContext(identity, peer, purpose, secret)

    // Records

    private fun send(message: ByteArray, session: Session, completion: Completion) {
        val id = Primitives.random(16)
        val pending = Pending(scope) { error ->
            receipts -= id.base64URL
            completion(error)
        }
        receipts[id.base64URL] = Receipt(session, pending)
        val record = Record(Record.Type.Message, id, message)
        handlers.transmit(session.seal(Envelope.Kind.Record, record.bytes)) { error ->
            if (error != null) pending.end(error) else pending.expire(RECEIPT_LIMIT)
        }
    }

    private fun onRecord(envelope: Envelope) {
        // This phone may have restarted. The peer should agree new keys instead of waiting.
        val session = session(envelope.sessionID)
            ?: return handlers.transmit(Envelope(Envelope.Kind.Reset, envelope.sessionID)) {}
        val record = session.open(envelope)?.let(Record::parse) ?: return
        when (record.type) {
            Record.Type.Receipt -> receipts[record.messageID.base64URL]?.pending?.end(null)
            Record.Type.Message -> handlers.received(record.content) {
                val receipt = Record(Record.Type.Receipt, record.messageID)
                handlers.transmit(session.seal(Envelope.Kind.Record, receipt.bytes)) {}
            }
        }
    }

    /** The peer no longer has a session. A forged reset can only cost a new handshake. */
    private fun onReset(sessionID: ByteArray) {
        val lost = session(sessionID) ?: return
        if (lost === current) current = null else previous = null
        for (receipt in receipts.values.filter { it.session === lost }) {
            receipt.pending.end(LinkError.SessionLost)
        }
    }

    private fun session(id: ByteArray) =
        listOfNotNull(current, previous).firstOrNull { it.id.contentEquals(id) }

    private companion object {
        val HANDSHAKE_LIMIT = 15.seconds
        val RECEIPT_LIMIT = 30.seconds

        /** How long the last session stays open after new keys, for messages already on their way. */
        val PREVIOUS_LIMIT = 60.seconds
    }
}

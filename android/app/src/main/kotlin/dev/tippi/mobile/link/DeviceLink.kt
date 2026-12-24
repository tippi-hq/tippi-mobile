package dev.tippi.mobile.link

import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineScope

/** Where the secrets shared with paired devices are kept. */
interface PeerSecrets {
    fun secret(peer: DeviceID): ByteArray?
    fun save(secret: ByteArray, peer: DeviceID, relay: RelayAddress)
    fun delete(peer: DeviceID)
}

/** This phone's connection, through one relay, to all the devices it is paired with there. */
class DeviceLink private constructor(
    private val scope: CoroutineScope,
    private val identity: Identity,
    val relay: RelayAddress,
    private val secrets: PeerSecrets,
    private val handlers: Handlers,
) {
    interface Handlers {
        /** Handles a message. The same one can come twice if the sender never heard that it arrived. */
        fun onMessage(from: DeviceID, message: ByteArray, done: () -> Unit)
        fun onUnpaired(peer: DeviceID)
        fun onClosed()
    }

    private class Exchange(val exchange: CodeExchange, val pending: Pending) {
        var answer: Envelope? = null
    }

    private lateinit var connection: RelayConnection
    private val links = mutableMapOf<DeviceID, PeerLink>()

    /** Secrets for the pairings under way right now. */
    private val pairing = mutableMapOf<DeviceID, ByteArray>()
    private var isPairing = false
    private val exchanges = mutableMapOf<DeviceID, Exchange>()

    val isOpen get() = !connection.isClosed

    /**
     * Pairs with the device showing this code. Returns that device's ID. If pairing starts and then
     * fails, neither device stays paired, even if they were before.
     */
    suspend fun pair(code: PairingCode): DeviceID {
        // One at a time, or two with the same device would end each other's.
        if (isPairing) throw LinkException(LinkError.Busy)
        isPairing = true
        try {
            val peer = when (code) {
                is ScannedCode -> join(code)
                is TypedCode -> find(code)
            }
            try {
                if (code is TypedCode) pairing[peer] = agree(code, peer)
                finished { link(peer).connect(Purpose.Pairing, it) }
                pairing -= peer
                // Until the relay hears this, the pairing ends by itself after five minutes.
                request(RelayFrame.confirm(peer))
                // It may have been unpaired again already.
                if (secrets.secret(peer) == null) throw LinkException(LinkError.NotPaired)
            } catch (failure: LinkException) {
                undo(peer)
                throw failure
            }
            return peer
        } finally {
            isPairing = false
        }
    }

    /** Sends an encrypted message. Returns once the other device has handled it. */
    suspend fun send(message: ByteArray, to: DeviceID) = finished { link(to).send(message, it) }

    /** Ends a pairing, on both devices. */
    suspend fun unpair(peer: DeviceID) {
        // Forgotten here first, so the pairing is over even if the relay can't be reached.
        val forgotten = runCatching { forget(peer) }
        request(RelayFrame.unpair(peer))
        forgotten.getOrThrow()
    }

    fun close() = connection.close()

    // Pairing

    private suspend fun join(code: ScannedCode): DeviceID {
        if (code.relay != relay) throw LinkException(LinkError.DifferentRelay)
        try {
            request(RelayFrame.join(code.host, code.invite))
        } catch (failure: LinkException) {
            // It may have worked all the same, so this ends like any pairing that fails.
            if (failure.error == LinkError.Closed || failure.error == LinkError.Timeout) undo(code.host)
            throw failure
        }
        pairing[code.host] = code.secret
        return code.host
    }

    /** The other device may think it worked. Ending it on both never leaves half a pairing. */
    private suspend fun undo(peer: DeviceID) {
        try {
            unpair(peer)
        } catch (_: LinkException) {
            // The relay is out of reach. This phone has still forgotten the other device.
        }
    }

    private suspend fun find(code: TypedCode): DeviceID {
        val written = code.name + code.secret
        if (written in triedCodes) throw LinkException(LinkError.CodeUnknown)
        val peer = request(RelayFrame.find(code.invite)) ?: throw LinkException(LinkError.CodeUnknown)
        // Asked again, because the same code may have been typed twice in the meantime.
        if (!triedCodes.add(written)) throw LinkException(LinkError.CodeUnknown)
        return peer
    }

    /** Turns the typed code into a secret with the device that shows it. */
    private suspend fun agree(code: TypedCode, peer: DeviceID): ByteArray {
        val exchange = CodeExchange.of(code, typing = identity.deviceID, showing = peer)
            ?: throw LinkException(LinkError.CodeWrong)
        try {
            finished { completion ->
                val pending = Pending(scope, completion)
                pending.expire(ANSWER_LIMIT)
                exchanges[peer] = Exchange(exchange, pending)
                transmit(exchange.start, peer) { error -> if (error != null) pending.end(error) }
            }
            return exchanges[peer]?.answer?.let(exchange::finish)
                ?: throw LinkException(LinkError.CodeWrong)
        } finally {
            exchanges -= peer
        }
    }

    // The relay

    private val events = object : RelayConnection.Handlers {
        override fun onMessage(from: DeviceID, payload: ByteArray) {
            val envelope = Envelope.parse(payload) ?: return
            if (envelope.kind == Envelope.Kind.CodeAnswer) {
                val waiting = exchanges[from] ?: return
                if (!waiting.exchange.sessionID.contentEquals(envelope.sessionID)) return
                // Only the first answer counts. More would be more guesses.
                if (waiting.answer != null) return
                waiting.answer = envelope
                waiting.pending.end(null)
            } else if (from in links || secrets.secret(from) != null) {
                link(from).receive(envelope)
            }
        }

        override fun onUnpaired(peer: DeviceID) {
            try {
                forget(peer)
            } catch (_: LinkException) {
                // The secret is useless anyway: the relay carries nothing for it any more.
            }
            handlers.onUnpaired(peer)
        }

        override fun onClosed() {
            for (link in links.values.toList()) link.dispose(LinkError.Closed)
            links.clear()
            for (exchange in exchanges.values.toList()) exchange.pending.end(LinkError.Closed)
            handlers.onClosed()
        }
    }

    private fun link(peer: DeviceID) = links.getOrPut(peer) {
        PeerLink(scope, identity, peer, object : PeerLink.Handlers {
            override fun secret(purpose: Purpose) = when (purpose) {
                Purpose.Pairing -> pairing[peer]
                Purpose.Session -> secrets.secret(peer)
            }

            override fun transmit(envelope: Envelope, completion: Completion) =
                transmit(envelope, peer, completion)

            override fun paired(pairSecret: ByteArray) = secrets.save(pairSecret, peer, relay)

            override fun received(message: ByteArray, done: () -> Unit) =
                handlers.onMessage(peer, message, done)
        })
    }

    private fun transmit(envelope: Envelope, peer: DeviceID, completion: Completion) =
        connection.request(RelayFrame.send(peer, envelope)) { error, _ -> completion(error) }

    private suspend fun request(frame: RelayFrame): DeviceID? {
        var device: DeviceID? = null
        finished { completion ->
            connection.request(frame) { error, found ->
                device = found
                completion(error)
            }
        }
        return device
    }

    private fun forget(peer: DeviceID) {
        pairing -= peer
        exchanges[peer]?.pending?.end(LinkError.NotPaired)
        links.remove(peer)?.dispose(LinkError.NotPaired)
        secrets.delete(peer)
    }

    companion object {
        /**
         * Typed codes that led to a device. They are used up, so a relay that finds one again is lying
         * to get another guess. Kept outside the connection, because the relay can end that whenever it
         * likes.
         */
        private val triedCodes = mutableSetOf<String>()
        private val ANSWER_LIMIT = 15.seconds

        /** Connects to the relay and signs in. */
        suspend fun connect(
            scope: CoroutineScope,
            relay: RelayAddress,
            identity: Identity,
            secrets: PeerSecrets,
            handlers: Handlers,
            socket: Socket = SystemSocket(relay, identity.deviceID),
        ): DeviceLink {
            val link = DeviceLink(scope, identity, relay, secrets, handlers)
            link.connection = RelayConnection.open(scope, relay, identity, socket, link.events)
            link.connection.start()
            return link
        }
    }
}

package dev.tippi.mobile.link

/**
 * What a handshake is for. Pairing proves both sides know the pairing code's secret. A session proves
 * both know the secret that pairing left behind.
 */
enum class Purpose(val number: Byte) {
    Pairing(1),
    Session(2);

    companion object {
        /** Reads what a hello is for, before deciding which secret to answer it with. */
        fun of(hello: Envelope): Purpose? =
            if (hello.body.size != 1 + Primitives.KEM_PUBLIC_KEY_LENGTH) null
            else entries.find { it.number == hello.body[0] }
    }
}

/** Who is taking part, and the secret they already share. */
class HandshakeContext(
    val identity: Identity,
    val peer: DeviceID,
    val purpose: Purpose,
    val sharedSecret: ByteArray,
)

/**
 * What both sides end up with. The pair secret is new, and only these two devices know it. After
 * pairing, both keep it for later sessions.
 */
class Established(val session: Session, val pairSecret: ByteArray)

/** The side that starts a handshake. Only the test vectors bring their own one-time values. */
class Initiator(
    private val context: HandshakeContext,
    val sessionID: ByteArray = Primitives.random(16),
    kemSeed: ByteArray = Primitives.random(32),
) {
    private val keys = checkNotNull(Primitives.kemKeyPair(kemSeed)) { "The seed has the wrong length" }
    var established: Established? = null
        private set

    val hello = Envelope(
        Envelope.Kind.Hello, sessionID, byteArrayOf(context.purpose.number) + keys.publicKey)

    /** Checks the reply is from the expected device. Returns the finish message to send back. */
    fun finish(reply: Envelope): Envelope? {
        if (established != null) return null
        if (reply.body.size != Primitives.KEM_CIPHERTEXT_LENGTH + Proof.LENGTH) return null
        val ciphertext = reply.body.first(Primitives.KEM_CIPHERTEXT_LENGTH)
        val transcript = hashOfHandshake(
            context.purpose, context.identity.deviceID, context.peer, hello, ciphertext)
        val proof = reply.body.after(Primitives.KEM_CIPHERTEXT_LENGTH)
        if (!Proof.isValid(proof, Role.Responder, context.peer, transcript)) return null
        val secret = Primitives.decapsulate(ciphertext, keys.secretKey) ?: return null
        val established = establish(Role.Initiator, context, sessionID, transcript, secret)
        this.established = established
        return established.session.seal(
            Envelope.Kind.Finish, Proof.make(Role.Initiator, context.identity, transcript))
    }

    /** Checks the peer worked out the same keys. The session may be used only after this. */
    fun complete(welcome: Envelope): Established? =
        established?.takeIf { it.session.open(welcome)?.isEmpty() == true }
}

/** The side that answers a handshake. */
class Responder private constructor(
    private val context: HandshakeContext,
    val reply: Envelope,
    private val transcript: ByteArray,
    private val established: Established,
) {
    /** Checks the peer's identity and keys. Returns what was established, and the welcome to send back. */
    fun complete(finish: Envelope): Pair<Established, Envelope>? {
        val proof = established.session.open(finish) ?: return null
        if (!Proof.isValid(proof, Role.Initiator, context.peer, transcript)) return null
        return established to established.session.seal(Envelope.Kind.Welcome, ByteArray(0))
    }

    companion object {
        /**
         * Returns null if the hello isn't a valid one for this purpose. Only the test vectors bring
         * their own one-time value.
         */
        fun answer(
            context: HandshakeContext,
            hello: Envelope,
            encapsulationSeed: ByteArray = Primitives.random(64),
        ): Responder? {
            if (Purpose.of(hello) != context.purpose) return null
            val new = Primitives.encapsulate(hello.body.after(1), encapsulationSeed) ?: return null
            val transcript = hashOfHandshake(
                context.purpose, context.peer, context.identity.deviceID, hello, new.ciphertext)
            val established =
                establish(Role.Responder, context, hello.sessionID, transcript, new.secret)
            val proof = Proof.make(Role.Responder, context.identity, transcript)
            val reply = Envelope(Envelope.Kind.Reply, hello.sessionID, new.ciphertext + proof)
            return Responder(context, reply, transcript, established)
        }
    }
}

private enum class Role(val label: String) { Initiator("initiator"), Responder("responder") }

/** A device's public key, and its signature over everything both sides said. */
private object Proof {
    const val LENGTH = Primitives.PUBLIC_KEY_LENGTH + Primitives.SIGNATURE_LENGTH

    fun make(role: Role, identity: Identity, transcript: ByteArray) =
        identity.publicKey + identity.sign(signed(role, transcript))

    fun isValid(proof: ByteArray, role: Role, peer: DeviceID, transcript: ByteArray): Boolean {
        if (proof.size != LENGTH) return false
        val publicKey = proof.first(Primitives.PUBLIC_KEY_LENGTH)
        val signature = proof.after(Primitives.PUBLIC_KEY_LENGTH)
        return DeviceID.of(publicKey) == peer &&
            Primitives.isSignature(signature, signed(role, transcript), publicKey)
    }

    private fun signed(role: Role, transcript: ByteArray) =
        "tippi v1 ${role.label}\u0000".encodeToByteArray() + transcript
}

/**
 * Hashes everything both sides said, so changing any of it makes the handshake fail. Every part has a
 * fixed length, so no two transcripts can read the same.
 */
private fun hashOfHandshake(
    purpose: Purpose, initiator: DeviceID, responder: DeviceID, hello: Envelope, ciphertext: ByteArray,
) = Primitives.sha256(
    "tippi v1 handshake\u0000".encodeToByteArray() + purpose.number +
        initiator.bytes + responder.bytes + hello.sessionID + hello.body + ciphertext)

/**
 * Derives the keys from the new secret and the one the devices already share. Signatures here aren't
 * quantum-safe on their own; mixing in the shared secret means forging one isn't enough.
 */
private fun establish(
    role: Role, context: HandshakeContext, sessionID: ByteArray, transcript: ByteArray, secret: ByteArray,
): Established {
    fun derive(label: String) =
        Primitives.derive("tippi v1 $label", secret + context.sharedSecret, salt = transcript)
    val toResponder = derive("initiator to responder")
    val toInitiator = derive("responder to initiator")
    val session = when (role) {
        Role.Initiator -> Session(sessionID, sending = toResponder, receiving = toInitiator)
        Role.Responder -> Session(sessionID, sending = toInitiator, receiving = toResponder)
    }
    return Established(session, pairSecret = derive("pair secret"))
}

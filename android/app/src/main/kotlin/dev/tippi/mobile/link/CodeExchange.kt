package dev.tippi.mobile.link

/**
 * Turns the code someone typed into a full-strength secret, with CPace from draft-irtf-cfrg-cpace-21,
 * ristretto255 and SHA-512. Nobody can test guesses against what was sent.
 */
class CodeExchange private constructor(
    val sessionID: ByteArray,
    private val scalar: ByteArray,
    private val share: ByteArray,
) {
    val start get() = Envelope(Envelope.Kind.CodeStart, sessionID, share)

    /** Returns the shared secret for the pairing handshake, or null if the code was wrong. */
    fun finish(answer: Envelope): ByteArray? {
        if (answer.body.size != SHARE_LENGTH + CHECK_LENGTH) return null
        val other = answer.body.first(SHARE_LENGTH)
        val point = Primitives.multiply(other, scalar) ?: return null
        val key = Primitives.sha512(
            withLengths("CPaceRistretto255_ISK".encodeToByteArray(), sessionID, point) +
                withLengths(share, ByteArray(0), other, ByteArray(0)))
        // An ordinary comparison is fine: the code is used up, so its timing helps no second guess.
        val check = Primitives.derive("tippi v2 code check", key)
        if (!check.contentEquals(answer.body.after(SHARE_LENGTH))) return null
        return Primitives.derive("tippi v2 code secret", key)
    }

    companion object {
        private const val SHARE_LENGTH = 32
        private const val CHECK_LENGTH = 32

        /**
         * [typing] is this phone, and [showing] the device that shows the code. Only the test vectors
         * bring their own one-time values.
         */
        fun of(
            code: TypedCode,
            typing: DeviceID,
            showing: DeviceID,
            sessionID: ByteArray = Primitives.random(16),
            random: ByteArray = Primitives.random(32),
        ): CodeExchange? {
            val channel = withLengths(
                "tippi v2 code".encodeToByteArray(), typing.bytes, showing.bytes,
                code.name.encodeToByteArray())
            // The group's order is just above 2^252, so a number of 252 bits is always in range.
            val scalar = random.copyOf()
            scalar[31] = (scalar[31].toInt() and 0x0f).toByte()
            val share =
                share(code.secret.encodeToByteArray(), channel, sessionID, scalar) ?: return null
            return CodeExchange(sessionID, scalar, share)
        }

        /** What one side sends: its scalar times a point that depends on the password. */
        private fun share(
            password: ByteArray, channel: ByteArray, sessionID: ByteArray, scalar: ByteArray,
        ): ByteArray? {
            val suite = "CPaceRistretto255".encodeToByteArray()
            // Zeros fill up the hash's first block, so its timing says nothing about the password.
            val padding = maxOf(0, 128 - 1 - withLengths(password, suite).size)
            val hash = Primitives.sha512(
                withLengths(suite, password, ByteArray(padding), channel, sessionID))
            return Primitives.pointFromHash(hash)?.let { Primitives.multiply(it, scalar) }
        }

        /** Joins byte strings with each one's length in front. All of ours are shorter than 128 bytes. */
        private fun withLengths(vararg parts: ByteArray) =
            parts.fold(ByteArray(0)) { joined, part -> joined + part.size.toByte() + part }
    }
}

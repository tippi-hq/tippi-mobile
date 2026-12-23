package dev.tippi.mobile.link

/** Which device something is from or for: the SHA-256 of its public key, as text. */
@JvmInline
value class DeviceID private constructor(val text: String) {
    val bytes: ByteArray get() = checkNotNull(text.fromBase64URL()) { "Only made from valid text" }

    companion object {
        fun of(publicKey: ByteArray) = DeviceID(Primitives.sha256(publicKey).base64URL)

        fun parse(text: String): DeviceID? =
            if (text.fromBase64URL()?.size == 32) DeviceID(text) else null
    }
}

/** This phone's own key pair. The ID is the fingerprint of the public key. */
class Identity private constructor(val seed: ByteArray, private val keys: KeyPair) {
    val publicKey get() = keys.publicKey
    val deviceID = DeviceID.of(keys.publicKey)

    fun sign(message: ByteArray) = Primitives.sign(message, keys.secretKey)

    /** Signs in to a relay. The relay's host is part of it, so no other relay can reuse the answer. */
    fun signIn(host: String, nonce: ByteArray) =
        sign("tippi-relay auth v1\u0000$host\u0000".encodeToByteArray() + deviceID.bytes + nonce)

    companion object {
        /** Without a seed it makes a new identity. Returns null if a saved seed is damaged. */
        fun of(seed: ByteArray = Primitives.random(32)): Identity? =
            Primitives.signingKey(seed)?.let { Identity(seed, it) }
    }
}

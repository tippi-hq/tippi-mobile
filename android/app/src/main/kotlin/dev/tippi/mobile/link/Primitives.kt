package dev.tippi.mobile.link

import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/** libsodium's functions, in `cpp/sodium.c`. Each returns null if it refuses its input. */
private object Sodium {
    init {
        System.loadLibrary("tippi")
    }

    external fun signKeyPair(seed: ByteArray): ByteArray?
    external fun sign(message: ByteArray, secretKey: ByteArray): ByteArray?
    external fun isSignature(signature: ByteArray, message: ByteArray, publicKey: ByteArray): Boolean
    external fun kemKeyPair(seed: ByteArray): ByteArray?
    external fun encapsulate(publicKey: ByteArray, seed: ByteArray): ByteArray?
    external fun decapsulate(ciphertext: ByteArray, secretKey: ByteArray): ByteArray?
    external fun pointFromHash(hash: ByteArray): ByteArray?
    external fun multiply(point: ByteArray, scalar: ByteArray): ByteArray?
}

class KeyPair(val publicKey: ByteArray, val secretKey: ByteArray)

class Encapsulated(val ciphertext: ByteArray, val secret: ByteArray)

/** The cryptography the protocol is built from, all of it libsodium's or the system's. */
object Primitives {
    const val KEM_PUBLIC_KEY_LENGTH = 1216
    const val KEM_CIPHERTEXT_LENGTH = 1120
    const val SIGNATURE_LENGTH = 64
    const val PUBLIC_KEY_LENGTH = 32

    private val randomness = SecureRandom()

    fun random(count: Int) = ByteArray(count).also(randomness::nextBytes)

    fun sha256(bytes: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(bytes)

    fun sha512(bytes: ByteArray): ByteArray = MessageDigest.getInstance("SHA-512").digest(bytes)

    /** HKDF-SHA-256 with 32 bytes of output. Every label in the protocol ends in a zero byte. */
    fun derive(label: String, input: ByteArray, salt: ByteArray = ByteArray(0)): ByteArray {
        // An empty salt counts as 32 zeros, and Android refuses an empty key.
        val key = hmac(if (salt.isEmpty()) ByteArray(32) else salt, input)
        // One hash is all the output needed, so this is the only round, and rounds count from 1.
        return hmac(key, "$label\u0000".encodeToByteArray() + 1)
    }

    private fun hmac(key: ByteArray, message: ByteArray): ByteArray =
        Mac.getInstance("HmacSHA256").run {
            init(SecretKeySpec(key, "HmacSHA256"))
            doFinal(message)
        }

    fun signingKey(seed: ByteArray) = Sodium.signKeyPair(seed)?.let { keyPair(it, PUBLIC_KEY_LENGTH) }

    fun sign(message: ByteArray, secretKey: ByteArray): ByteArray =
        checkNotNull(Sodium.sign(message, secretKey)) { "The signing key has the wrong length" }

    fun isSignature(signature: ByteArray, message: ByteArray, publicKey: ByteArray) =
        Sodium.isSignature(signature, message, publicKey)

    fun kemKeyPair(seed: ByteArray) = Sodium.kemKeyPair(seed)?.let { keyPair(it, KEM_PUBLIC_KEY_LENGTH) }

    /** Makes a secret that only the holder of the public key can open. Returns null if the key is bad. */
    fun encapsulate(publicKey: ByteArray, seed: ByteArray) = Sodium.encapsulate(publicKey, seed)?.let {
        Encapsulated(it.first(KEM_CIPHERTEXT_LENGTH), it.after(KEM_CIPHERTEXT_LENGTH))
    }

    fun decapsulate(ciphertext: ByteArray, secretKey: ByteArray) = Sodium.decapsulate(ciphertext, secretKey)

    fun pointFromHash(hash: ByteArray) = Sodium.pointFromHash(hash)

    /** Returns null if the point isn't valid, or if the result is the neutral element. */
    fun multiply(point: ByteArray, scalar: ByteArray) = Sodium.multiply(point, scalar)

    private fun keyPair(both: ByteArray, publicLength: Int) =
        KeyPair(both.first(publicLength), both.after(publicLength))
}

fun ByteArray.first(count: Int): ByteArray = copyOfRange(0, count)

fun ByteArray.after(count: Int): ByteArray = copyOfRange(count, size)

val ByteArray.base64URL: String get() = Base64.getUrlEncoder().withoutPadding().encodeToString(this)

/**
 * Reads unpadded base64url. Returns null unless the text is exactly how these bytes are written: two
 * spellings of one value would let an ID or a code pass as a new one.
 */
fun String.fromBase64URL(): ByteArray? {
    val bytes = try {
        Base64.getUrlDecoder().decode(this)
    } catch (_: IllegalArgumentException) {
        return null
    }
    return bytes.takeIf { it.base64URL == this }
}

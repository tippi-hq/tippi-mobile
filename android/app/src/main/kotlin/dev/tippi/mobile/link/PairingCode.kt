package dev.tippi.mobile.link

import java.net.URLDecoder

/** A one-time code from another device. Anyone who sees it can pair, once. */
sealed interface PairingCode {
    companion object {
        /** Reads what was scanned or typed. Returns null if it isn't a code. */
        fun parse(text: String): PairingCode? = ScannedCode.parse(text) ?: TypedCode.parse(text)
    }
}

/** What a QR code holds. [host] is the device showing the code. */
class ScannedCode private constructor(
    val relay: RelayAddress, val host: DeviceID, val secret: ByteArray,
) : PairingCode {
    /** The ID the relay knows this code by. */
    val invite get() = Primitives.derive("tippi v1 invite id", secret).base64URL

    companion object {
        private const val PREFIX = "tippi://pair?"

        /** An app link can come from anywhere, so nothing in it is trusted before it is checked. */
        fun parse(text: String): ScannedCode? {
            if (!text.startsWith(PREFIX)) return null
            val values = text.removePrefix(PREFIX).substringBefore('#').split('&').reversed()
                .associate { it.substringBefore('=') to it.substringAfter('=', "") }
            if (values["v"] != "1") return null
            val relay = values["relay"]?.let(::decode)?.let(RelayAddress::parse)
            val host = values["host"]?.let(DeviceID::parse)
            val secret = values["secret"]?.fromBase64URL()?.takeIf { it.size == 32 }
            if (relay == null || host == null || secret == null) return null
            return ScannedCode(relay, host, secret)
        }

        private fun decode(value: String) = try {
            URLDecoder.decode(value, "UTF-8")
        } catch (_: IllegalArgumentException) {
            null
        }
    }
}

/**
 * A code short enough to type, such as K7QM4X-10TP. The relay finds the device by its [name], and must
 * never see its [secret].
 */
class TypedCode private constructor(val name: String, val secret: String) : PairingCode {
    /** The ID the relay knows this code by. It says nothing about the secret. */
    val invite get() = Primitives.derive("tippi v2 code name", name.encodeToByteArray()).base64URL

    companion object {
        /** Digits and capital letters, without the ones that look like others: I, L, O and U. */
        private const val CHARACTERS = "0123456789ABCDEFGHJKMNPQRSTVWXYZ"
        private const val NAME_LENGTH = 6
        private const val SECRET_LENGTH = 4

        fun parse(text: String): TypedCode? {
            val typed = clean(text)
            if (typed.length != NAME_LENGTH + SECRET_LENGTH) return null
            if (typed.any { it !in CHARACTERS }) return null
            return TypedCode(typed.take(NAME_LENGTH), typed.drop(NAME_LENGTH))
        }

        /** Takes out what doesn't matter and settles which character was meant. */
        private fun clean(text: String) = text
            .filterNot { it.isWhitespace() || it.category == CharCategory.DASH_PUNCTUATION }
            // Only ASCII, because upper-casing other letters differs between languages: ß becomes SS.
            .map { if (it in 'a'..'z') it.uppercaseChar() else it }
            .joinToString("") {
                when (it) {
                    'O' -> "0"
                    'I', 'L' -> "1"
                    else -> it.toString()
                }
            }
    }
}

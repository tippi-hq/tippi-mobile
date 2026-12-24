package dev.tippi.mobile.link

import java.net.URLDecoder
import java.util.Locale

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
 * A code short enough to type, such as KQOMX-WITPB. The relay finds the device by its [name], and must
 * never see its [secret].
 */
class TypedCode private constructor(val name: String, val secret: String) : PairingCode {
    /** The ID the relay knows this code by. It says nothing about the secret. */
    val invite get() = Primitives.derive("tippi v2 code name", name.encodeToByteArray()).base64URL

    companion object {
        private const val NAME_LENGTH = 6
        private const val LENGTH = 10

        fun parse(text: String): TypedCode? {
            val typed = clean(text)
            if (typed.length != LENGTH || !isLetters(typed)) return null
            return TypedCode(typed.take(NAME_LENGTH), typed.drop(NAME_LENGTH))
        }

        /** What the field shows after a change: capital letters, and the dash once the first half is in. */
        fun whileTyping(text: String, before: String): String {
            // The letter goes with the dash, or the dash would come straight back.
            if ("$text-" == before) return text.dropLast(1)
            val typed = clean(text)
            // A pasted link is left alone.
            if (typed.length > LENGTH || !isLetters(typed)) return text
            // The dash only moves for letters added at the end, because the cursor moves there.
            if (!text.startsWith(before)) return text.uppercase(Locale.ROOT)
            if (typed.length < LENGTH / 2) return typed
            return "${typed.take(LENGTH / 2)}-${typed.drop(LENGTH / 2)}"
        }

        private fun isLetters(text: String) = text.all { it in 'A'..'Z' }

        /** Takes out what doesn't matter and settles which letter was meant. */
        private fun clean(text: String) = text
            .filterNot { it.isWhitespace() || it.category == CharCategory.DASH_PUNCTUATION }
            // Only ASCII, because upper-casing other letters differs between languages: ß becomes SS.
            .map { if (it in 'a'..'z') it.uppercaseChar() else it }
            .joinToString("") {
                when (it) {
                    '0' -> "O"
                    '1' -> "I"
                    else -> it.toString()
                }
            }
    }
}

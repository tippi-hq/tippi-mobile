package dev.tippi.mobile.machines

import dev.tippi.mobile.link.readJson
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import org.json.JSONObject

/** What devices say to each other inside the encrypted link, as JSON. */
sealed interface Message {
    fun encoded(): ByteArray

    /** What the device calls itself. Each device says it whenever it connects. */
    data class Name(val name: String) : Message {
        override fun encoded() =
            JSONObject().put("type", "name").put("name", name).toString().encodeToByteArray()
    }

    companion object {
        private const val LONGEST_NAME = 64
        private val HIDDEN = setOf(
            Character.CONTROL, Character.FORMAT, Character.LINE_SEPARATOR, Character.PARAGRAPH_SEPARATOR,
            // Half a character.
            Character.SURROGATE)

        /** Returns null for anything this app doesn't know, which a newer device may well send. */
        fun parse(bytes: ByteArray): Message? {
            val text = try {
                Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString()
            } catch (_: CharacterCodingException) {
                return null
            }
            val message = readJson(text)
            if (message?.get("type") != "name") return null
            // Shown in the app, so no line breaks, and nothing that hides or reorders the text around it.
            val shown = message["name"].orEmpty().codePoints()
                .filter { Character.getType(it).toByte() !in HIDDEN }.toArray()
            val trimmed = String(shown, 0, shown.size).trim()
            if (trimmed.isEmpty()) return null
            val length = minOf(LONGEST_NAME, trimmed.codePointCount(0, trimmed.length))
            return Name(trimmed.take(trimmed.offsetByCodePoints(0, length)))
        }
    }
}

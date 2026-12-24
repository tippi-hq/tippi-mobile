package dev.tippi.mobile.machines

import dev.tippi.mobile.link.fields
import dev.tippi.mobile.link.number
import dev.tippi.mobile.link.readJson
import dev.tippi.mobile.link.text
import dev.tippi.mobile.link.texts
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.util.Base64
import org.json.JSONObject

/** What devices say to each other inside the encrypted link, as JSON. docs/architecture.md lists them. */
sealed interface Message {
    /** One part of the content of a request or an answer, and whether another follows. */
    class Part(val content: ByteArray = ByteArray(0), val more: Boolean = false)

    /** What the device calls itself. Each device says it whenever it connects. */
    data class Name(val name: String) : Message

    data class Request(
        val id: String, val method: String, val path: String, val headers: Map<String, String>, val part: Part,
    ) : Message

    data class Response(
        val id: String, val status: Int, val headers: Map<String, String>, val part: Part,
    ) : Message

    /** The parts count up from 1. What starts the request or answer is number 0. */
    data class Next(val id: String, val number: Int, val part: Part) : Message

    /** Either side gives up on a request. */
    data class Cancel(val id: String) : Message

    fun encoded(): ByteArray = when (this) {
        is Name -> format("name").put("name", name)
        is Request -> format("request", id).put("method", method).put("path", path)
            .put("headers", JSONObject(headers)).put(part)
        is Response -> format("response", id).put("status", status).put("headers", JSONObject(headers)).put(part)
        is Next -> format("part", id).put("n", number).put(part)
        is Cancel -> format("cancel", id)
    }.toString().encodeToByteArray()

    companion object {
        private const val LONGEST_NAME = 64

        /** No part may unpack to more, however small it arrives. */
        private const val LARGEST_PART = 1024 * 1024
        private val HIDDEN = setOf(
            Character.CONTROL, Character.FORMAT, Character.LINE_SEPARATOR, Character.PARAGRAPH_SEPARATOR,
            // Half a character.
            Character.SURROGATE)

        private class Format {
            var type: String? = null
            var name: String? = null
            var id: String? = null
            var method: String? = null
            var path: String? = null
            var status: Int? = null
            var n: Int? = null
            var headers = emptyMap<String, String>()
            var body: String? = null
            var more = false
        }

        /** Returns null for anything this app doesn't know, which a newer device may well send. */
        fun parse(bytes: ByteArray): Message? {
            val text = try {
                Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString()
            } catch (_: CharacterCodingException) {
                return null
            }
            val message = read(text) ?: return null
            if (message.type == "name") return message.name?.let(::shown)?.let(::Name)
            val id = message.id ?: return null
            // Leaving out a part it can't read would pass off what is left as the whole.
            val part = part(message) ?: return Cancel(id)
            return when (message.type) {
                "request" ->
                    Request(id, message.method ?: return null, message.path ?: return null, message.headers, part)
                "response" -> Response(id, message.status ?: return null, message.headers, part)
                "part" -> Next(id, message.n ?: return null, part)
                "cancel" -> Cancel(id)
                else -> null
            }
        }

        private fun read(text: String) = readJson(text) {
            Format().apply {
                fields { name ->
                    when (name) {
                        "type" -> type = text()
                        "name" -> this.name = text()
                        "id" -> id = text()
                        "method" -> method = text()
                        "path" -> path = text()
                        "status" -> status = number()
                        "n" -> n = number()
                        "headers" -> headers = texts()
                        "body" -> body = text()
                        "more" -> more = nextBoolean()
                        else -> skipValue()
                    }
                }
            }
        }

        private fun part(message: Format): Part? {
            val body = message.body ?: return Part(more = message.more)
            val packed = body.fromBase64() ?: return null
            return Deflate.unpack(packed, LARGEST_PART)?.let { Part(it, message.more) }
        }

        /** A name fit to show, or null if nothing is left of it. */
        private fun shown(name: String): String? {
            // Shown in the app, so no line breaks, and nothing that hides or reorders the text around it.
            val shown = name.codePoints().filter { Character.getType(it).toByte() !in HIDDEN }.toArray()
            val trimmed = String(shown, 0, shown.size).trim()
            if (trimmed.isEmpty()) return null
            val length = minOf(LONGEST_NAME, trimmed.codePointCount(0, trimmed.length))
            return trimmed.take(trimmed.offsetByCodePoints(0, length))
        }

        private fun format(type: String, id: String? = null) = JSONObject().put("type", type).putOpt("id", id)

        private fun JSONObject.put(part: Part) = apply {
            if (part.content.isNotEmpty()) put("body", Deflate.pack(part.content).base64)
            if (part.more) put("more", true)
        }
    }
}

val ByteArray.base64: String get() = Base64.getEncoder().encodeToString(this)

/** Returns null if it isn't base64. */
fun String.fromBase64(): ByteArray? = try {
    Base64.getDecoder().decode(this)
} catch (_: IllegalArgumentException) {
    null
}

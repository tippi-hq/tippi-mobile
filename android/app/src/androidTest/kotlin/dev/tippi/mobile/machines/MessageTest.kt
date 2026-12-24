package dev.tippi.mobile.machines

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MessageTest {
    private fun message(json: String) = Message.parse(json.encodeToByteArray())

    /** The same text for messages that say the same. Arrays only equal themselves. */
    private fun shown(message: Message?) = when (message) {
        is Message.Request -> message.copy(part = NONE).toString() + shown(message.part)
        is Message.Response -> message.copy(part = NONE).toString() + shown(message.part)
        is Message.Next -> message.copy(part = NONE).toString() + shown(message.part)
        else -> message.toString()
    }

    private fun shown(part: Message.Part) = "${part.content.decodeToString()} ${part.more}"

    @Test
    fun namesArrive() {
        val name = Message.Name("Naveen's Mac")
        assertEquals(name, Message.parse(name.encoded()))
    }

    @Test
    fun namesCannotUpsetTheScreen() {
        assertEquals(Message.Name("ab"), message("""{"type":"name","name":" a\n\u202eb\u0000\ud800 "}"""))
        // A tag character, which takes two chars in Kotlin.
        assertEquals(Message.Name("ab"), message("""{"type":"name","name":"a\udb40\udc41b"}"""))
        assertEquals(
            Message.Name("😀".repeat(64)), message("""{"type":"name","name":"${"😀".repeat(5000)}"}"""))
    }

    @Test
    fun anythingElseIsNoMessage() {
        val others = listOf(
            "", "[]", """{"type":"name"}""", """{"type":"name","name":" "}""", """{"type":"name","name":5}""",
            """{"type":"name","name":"\uZZZZ"}""", """{"type":"error","id":-1,"cod":"x"}/}""",
            """{"type":"name","name":{}}""", """{"type":"new","name":"x"}""", "[".repeat(100_000),
            """{"type":"response","id":"a","status":200,"headers":${"{\"a\":".repeat(100_000)}""")
        for (json in others) assertNull(json.take(50), message(json))
    }

    @Test
    fun requestsArriveAsTheyWereSent() {
        val part = Message.Part("hello".encodeToByteArray(), more = true)
        val messages = listOf(
            Message.Request("a", "POST", "/v1/x?y", mapOf("range" to "z"), part),
            Message.Request("a", "GET", "/", emptyMap(), Message.Part()),
            Message.Response("a", 200, mapOf("etag" to "1"), part), Message.Next("a", 3, part),
            Message.Next("a", 1, Message.Part()), Message.Cancel("a"))
        for (message in messages) assertEquals(shown(message), shown(Message.parse(message.encoded())))
    }

    /** As Node's `deflateRawSync("hello")` packs it. */
    @Test
    fun contentIsRawDeflate() {
        val read = message("""{"type":"part","id":"a","n":1,"body":"y0jNyckHAA==","more":true}""")
        val expected = Message.Next("a", 1, Message.Part("hello".encodeToByteArray(), more = true))
        assertEquals(shown(expected), shown(read))
    }

    @Test
    fun contentThatCannotBeReadEndsTheRequest() {
        // The last one is "hello" without its end.
        for (body in listOf("!", "AAAA", "", "y0jNyck=")) {
            val read = message("""{"type":"part","id":"a","n":1,"body":"$body","more":true}""")
            assertEquals(body, Message.Cancel("a"), read)
        }
    }

    @Test
    fun aSmallMessageCannotFillTheMemory() {
        val allowed = ByteArray(1024 * 1024)
        val fits = Message.parse(Message.Next("a", 1, Message.Part(allowed)).encoded()) as? Message.Next
        assertArrayEquals(allowed, fits?.part?.content)
        val bomb = Message.Next("a", 1, Message.Part(allowed + 0))
        assertEquals(Message.Cancel("a"), Message.parse(bomb.encoded()))
    }

    @Test
    fun aMessageWithSomethingMissingOrWrongIsNone() {
        val wrong = listOf(
            """{"type":"part","id":"a"}""", """{"type":"part","n":1}""", """{"type":"response","id":"a"}""",
            """{"type":"request","id":"a","method":"GET"}""", """{"type":"cancel"}""",
            """{"type":"part","id":"a","n":"1"}""", """{"type":"part","id":"a","n":1,"more":"true"}""")
        for (json in wrong) assertNull(json, message(json))
    }

    private companion object {
        val NONE = Message.Part()
    }
}

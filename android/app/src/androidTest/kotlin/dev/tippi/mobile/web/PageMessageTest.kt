package dev.tippi.mobile.web

import dev.tippi.mobile.link.base64URL
import dev.tippi.mobile.machines.base64
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PageMessageTest {
    private val id = ByteArray(16) { 1 }.base64URL

    private fun message(vararg fields: Pair<String, Any>): PageMessage? {
        val all = mapOf("type" to "request", "id" to id, "method" to "GET", "path" to "/v1/x") + fields
        return PageMessage.parse(JSONObject(all).toString())
    }

    @Test
    fun aRequestIsReadInFull() {
        val headers = mapOf(
            "content-type" to "text/plain", "range" to "bytes=0-", "x-tippi-phone" to "", "cookie" to "a")
        val read = message(
            "method" to "POST", "path" to "/v1/a?b", "body" to "hi".encodeToByteArray().base64,
            "headers" to headers) as? PageMessage.Request
        assertEquals(id, read?.id)
        assertEquals("POST" to "/v1/a?b", read?.request?.let { it.method to it.path })
        assertEquals(mapOf("content-type" to "text/plain", "range" to "bytes=0-"), read?.request?.headers)
        assertEquals("hi", read?.request?.content?.decodeToString())
    }

    @Test
    fun theOthersAreReadToo() {
        assertEquals(PageMessage.Machines, PageMessage.parse("""{"type":"machines"}"""))
        assertEquals(PageMessage.Cancel("a"), PageMessage.parse("""{"type":"cancel","id":"a"}"""))
        val asked = PageMessage.parse("""{"type":"notifications","id":"a","ask":"request"}""")
        assertEquals(PageMessage.Notifications("a", PageMessage.AboutNotifications.Request), asked)
        assertNull(PageMessage.parse("""{"type":"notifications","id":"a","ask":"send"}"""))
        assertNull(PageMessage.parse("""{"type":"notifications","ask":"request"}"""))
    }

    @Test
    fun whatIsAboutFilesIsRead() {
        assertEquals(
            PageMessage.Pick("a", PageMessage.Source.Camera, original = true),
            PageMessage.parse("""{"type":"pick","id":"a","from":"camera","original":true}"""))
        assertEquals(
            PageMessage.Pick("a", PageMessage.Source.Files, original = false),
            PageMessage.parse("""{"type":"pick","id":"a","from":"files"}"""))
        assertEquals(PageMessage.Shared("a"), PageMessage.parse("""{"type":"shared","id":"a"}"""))
        assertEquals(PageMessage.Taken(listOf("a")), PageMessage.parse("""{"type":"taken","shares":["a"]}"""))
        assertEquals(
            PageMessage.File("a", PageMessage.AboutFile.Save, "/v1/projects/x", "b"),
            PageMessage.parse("""{"type":"file","id":"a","ask":"save","path":"/v1/projects/x","name":"b"}"""))
    }

    @Test
    fun aRequestTheAppWillNotCarryIsRefused() {
        val wrong = listOf(
            "path" to "/", "path" to "/index.html", "path" to "https://example.com/v1/x", "path" to "/v1",
            "path" to "/v1/" + "x".repeat(8192), "method" to "CONNECT", "method" to "get",
            "body" to "not base64!")
        for (field in wrong) {
            assertEquals(field.toString().take(50), PageMessage.Refused(id, 400), message(field))
        }
    }

    @Test
    fun aRequestCanBeAMegabyteAndNoMore() {
        val content = ByteArray(1024 * 1024)
        val largest = message("body" to content.base64) as? PageMessage.Request
        assertArrayEquals(content, largest?.request?.content)
        assertEquals(PageMessage.Refused(id, 413), message("body" to (content + 0).base64))
    }

    @Test
    fun anythingElseIsIgnored() {
        val others = listOf(
            "id" to "short", "id" to "!", "type" to "keys", "type" to "", "headers" to mapOf("range" to 1))
        for (field in others) assertNull(field.toString(), message(field))
    }

    @Test
    fun whatIsNoMessageIsIgnored() {
        val others = listOf(
            "", "null", "[]", """{"type":"cancel"}""", """{"type":"request"}""", "{\"a\":".repeat(100_000),
            """{"type":"shared"}""", """{"type":"taken"}""", """{"type":"taken","shares":[1]}""", """{"type":"pick","from":"files"}""",
            """{"type":"pick","id":"a","from":"keystore"}""", """{"type":"file","id":"a","ask":"open","name":"b"}""",
            """{"type":"file","id":"a","ask":"delete","path":"/v1/projects/x","name":"b"}""")
        for (text in others) assertNull(text.take(50), PageMessage.parse(text))
    }
}

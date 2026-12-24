package dev.tippi.mobile.web

import dev.tippi.mobile.files.PageFiles
import dev.tippi.mobile.files.PhoneFile
import dev.tippi.mobile.files.SharedInbox
import dev.tippi.mobile.link.fields
import dev.tippi.mobile.link.fromBase64URL
import dev.tippi.mobile.link.list
import dev.tippi.mobile.link.readJson
import dev.tippi.mobile.link.text
import dev.tippi.mobile.link.texts
import dev.tippi.mobile.machines.Answer
import dev.tippi.mobile.machines.Request as MachineRequest
import dev.tippi.mobile.machines.base64
import dev.tippi.mobile.machines.fromBase64
import dev.tippi.mobile.push.Notices
import org.json.JSONArray
import org.json.JSONObject

/**
 * What the page asks of the app over the bridge. Anything else is refused: the page is checked, but what it
 * shows comes from agents.
 */
sealed interface PageMessage {
    class Request(val id: String, val request: MachineRequest) : PageMessage
    data class Cancel(val id: String) : PageMessage

    /** A request that the app won't carry. The page has to hear that, or it waits forever. */
    data class Refused(val id: String, val status: Int) : PageMessage

    /** Opens the app's own list of paired machines. */
    data object Machines : PageMessage

    /** Something of the page is on screen. The app's own script says so, not the web UI. */
    data object Drawn : PageMessage
    data class Notifications(val id: String, val ask: AboutNotifications) : PageMessage

    /** What the page wants to know or do about notifications. */
    enum class AboutNotifications(val text: String) {
        Permission("permission"), Request("request"), Settings("settings")
    }

    /** Has the user pick files. [original] leaves photos and videos as they are. */
    data class Pick(val id: String, val from: Source, val original: Boolean) : PageMessage
    enum class Source(val text: String) {
        Photos("photos"), Camera("camera"), Files("files")
    }

    /** Asks for what other apps have shared. */
    data class Shared(val id: String) : PageMessage

    /** These shares are in a chat, or the user doesn't want them. */
    data class Taken(val shares: List<String>) : PageMessage

    /** Opens or saves a file of the machine's. */
    data class File(val id: String, val ask: AboutFile, val path: String, val name: String) : PageMessage
    enum class AboutFile(val text: String) {
        Open("open"), Save("save")
    }

    companion object {
        private val METHODS = setOf("GET", "POST", "PUT", "PATCH", "DELETE")
        private val HEADERS = setOf("content-type", "range")
        const val LONGEST_PATH = 8192
        private const val LARGEST_CONTENT = 1024 * 1024

        private class Format {
            var type: String? = null
            var id: String? = null
            var method: String? = null
            var path: String? = null
            var headers = emptyMap<String, String>()
            var body = ""
            var ask: String? = null
            var from: String? = null
            var original = false
            var name: String? = null
            var shares: List<String>? = null
        }

        /** Returns null for anything the page may not ask for. */
        fun parse(text: String): PageMessage? {
            val message = read(text) ?: return null
            return when (message.type) {
                "machines" -> Machines
                "drawn" -> Drawn
                "notifications" -> {
                    val ask = AboutNotifications.entries.find { it.text == message.ask } ?: return null
                    message.id?.let { Notifications(it, ask) }
                }
                "cancel" -> message.id?.let(::Cancel)
                "request" -> request(message)
                "pick" -> {
                    val from = Source.entries.find { it.text == message.from } ?: return null
                    message.id?.let { Pick(it, from, message.original) }
                }
                "shared" -> message.id?.let(::Shared)
                "taken" -> message.shares?.let(::Taken)
                "file" -> file(message)
                else -> null
            }
        }

        private fun request(message: Format): PageMessage? {
            val id = message.id?.takeIf { it.fromBase64URL()?.size == 16 } ?: return null
            val method = message.method?.takeIf { it in METHODS } ?: return Refused(id, 400)
            val path = message.path
                ?.takeIf { it.startsWith("/v1/") && it.encodeToByteArray().size <= LONGEST_PATH }
                ?: return Refused(id, 400)
            val content = message.body.fromBase64() ?: return Refused(id, 400)
            if (content.size > LARGEST_CONTENT) return Refused(id, 413)
            return Request(id, MachineRequest(path, method, message.headers.filterKeys { it in HEADERS }, content))
        }

        private fun file(message: Format): File? {
            val ask = AboutFile.entries.find { it.text == message.ask } ?: return null
            return File(message.id ?: return null, ask, message.path ?: return null, message.name ?: return null)
        }

        private fun read(text: String) = readJson(text) {
            Format().apply {
                fields { name ->
                    when (name) {
                        "type" -> type = text()
                        "id" -> id = text()
                        "method" -> method = text()
                        "path" -> path = text()
                        "headers" -> headers = texts()
                        "body" -> body = text()
                        "ask" -> ask = text()
                        "from" -> from = text()
                        "original" -> original = nextBoolean()
                        "name" -> this@apply.name = text()
                        "shares" -> shares = list { text() }
                        else -> skipValue()
                    }
                }
            }
        }
    }
}

/** What the app says to the page about a request that it won't carry. */
fun PageMessage.Refused.toPage(): String {
    val reason = if (status == 413) "The request is too large" else "The app can't send this request"
    return JSONObject().put("type", "response").put("id", id).put("status", status)
        .put("headers", JSONObject().put("content-type", "application/json"))
        .put("body", JSONObject().put("error", reason).toString().encodeToByteArray().base64).toString()
}

/** What the app says to the page: a machine's answer to one of its requests. */
fun Answer.toPage(id: String): String {
    val answer = JSONObject().put("id", id)
    when (this) {
        is Answer.Started ->
            answer.put("type", "response").put("status", status).put("headers", JSONObject(headers)).put("more", true)
        is Answer.Content -> answer.put("type", "part").put("body", content.base64).put("more", true)
        Answer.Ended -> answer.put("type", "part")
        Answer.Lost -> answer.put("type", "cancel")
    }
    return answer.toString()
}

/** What the app says to the page about notifications. */
fun Notices.Permission.toPage(asked: PageMessage.Notifications): String = JSONObject()
    .put("type", "notifications").put("id", asked.id).put("ask", asked.ask.text)
    .put("permission", name.lowercase()).toString()

/** What the user picked. */
fun List<PhoneFile>.toPage(asked: PageMessage.Pick): String =
    JSONObject().put("type", "picked").put("id", asked.id).put("files", toJson()).toString()

/** What other apps have shared. */
fun SharedInbox.Contents.toPage(asked: PageMessage.Shared): String = JSONObject()
    .put("type", "shared").put("id", asked.id).put("shares", JSONArray(shares)).put("waiting", isWaiting)
    .put("files", files.toJson()).put("text", text).toString()

private fun List<PhoneFile>.toJson() = JSONArray(map {
    JSONObject().put("name", it.name).put("type", it.type).put("size", it.size).putOpt("path", it.path)
})

/** What came of opening or saving a file. */
fun PageFiles.Status.toPage(asked: PageMessage.File): String =
    JSONObject().put("type", "file").put("id", asked.id).put("status", text).toString()

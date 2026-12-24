package dev.tippi.mobile.push

import android.util.JsonReader
import android.util.JsonToken
import dev.tippi.mobile.link.DeviceID
import dev.tippi.mobile.link.LinkException
import dev.tippi.mobile.link.fields
import dev.tippi.mobile.link.readJson
import dev.tippi.mobile.link.text
import dev.tippi.mobile.machines.Machine
import dev.tippi.mobile.machines.Phone
import dev.tippi.mobile.machines.Request
import dev.tippi.mobile.machines.fetch
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import org.json.JSONArray
import org.json.JSONObject

/** What a machine has to tell its user, and what is over. docs/architecture.md describes both. */
class News(val notices: List<Notice>, val withdrawn: List<String>) {
    companion object {
        /** As many as a machine keeps. More would bury the user in them. */
        private const val MOST = 50
        private const val LONGEST_ID = 100

        /** Returns null unless all of it can be read. */
        fun parse(json: ByteArray): News? = readJson(json.decodeToString()) {
            var notices: List<Notice>? = null
            var withdrawn: List<String>? = null
            fields { name ->
                when (name) {
                    "notices" -> notices = list { notice() }
                    "withdrawn" -> withdrawn = list { text() }
                    else -> skipValue()
                }
            }
            News(requireNotNull(notices).takeLast(MOST), requireNotNull(withdrawn).takeLast(MOST))
        }

        private fun <T> JsonReader.list(read: JsonReader.() -> T): List<T> = buildList {
            beginArray()
            while (peek() != JsonToken.END_ARRAY) add(read())
            endArray()
        }

        private fun JsonReader.notice(): Notice {
            val texts = buildMap {
                fields { name -> if (peek() == JsonToken.STRING) put(name, nextString()) else skipValue() }
            }
            val id = texts.getValue("id")
            // A machine's own are far shorter, and Android ends an app that hands it too much.
            require(id.length <= LONGEST_ID)
            return Notice(
                id, texts.getValue("urgency"),
                requireNotNull(ChatPlace.of(texts.getValue("sessionId"), texts["focusId"])),
                texts.getValue("title"), texts.getValue("body"))
        }
    }
}

class Notice(val id: String, val urgency: String, val chat: ChatPlace, val title: String, val body: String)

/** A chat, and the message or question in it that a notice is about. */
class ChatPlace private constructor(val sessionId: String, val focusId: String?) {
    /** Where the web UI shows it. */
    val path get() = "/chat/$sessionId" + focusId?.let { "?focus=$it" }.orEmpty()

    companion object {
        private val ID = Regex("[0-9A-HJKMNP-TV-Z]{26}")

        /** They become part of an address, so it returns null if anything else tries to pass for one. */
        fun of(sessionId: String, focusId: String? = null): ChatPlace? =
            if (ID.matches(sessionId) && (focusId == null || ID.matches(focusId))) ChatPlace(sessionId, focusId)
            else null
    }
}

private const val NEWS_PATH = "/v1/notifications/phone/news"

/** Android gives the app 20 seconds for a push. No machine may use them up for the others. */
private val NEWS_LIMIT = 10.seconds
private val TOLD_LIMIT = 5.seconds

/** Far more than a machine has to tell. The same as on iPhone, where there is little memory for it. */
private const val LARGEST_NEWS = 256 * 1024

/** Asks all these machines at once. One that doesn't answer is left out. */
suspend fun Phone.news(from: List<Machine>): List<Pair<Machine, News>> = coroutineScope {
    from.map { machine ->
        async {
            try {
                val answer = fetch(Request(NEWS_PATH), machine.id, limit = NEWS_LIMIT, largest = LARGEST_NEWS)
                News.parse(answer)?.let { machine to it }
            } catch (_: LinkException) {
                null
            }
        }
    }.awaitAll().filterNotNull()
}

/** Says what is shown now, and what is taken back. If it doesn't arrive, the machine repeats both. */
suspend fun Phone.setTold(shown: List<String>, withdrawn: List<String>, to: DeviceID) {
    if (shown.isEmpty() && withdrawn.isEmpty()) return
    val content = JSONObject().put("shown", JSONArray(shown)).put("withdrawn", JSONArray(withdrawn))
    val headers = mapOf("content-type" to "application/json")
    try {
        val request = Request("$NEWS_PATH/told", "POST", headers, content.toString().encodeToByteArray())
        fetch(request, to, limit = TOLD_LIMIT)
    } catch (_: LinkException) {
        // The machine repeats them.
    }
}

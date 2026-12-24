package dev.tippi.mobile.web

import dev.tippi.mobile.link.FakeMachine
import dev.tippi.mobile.link.Primitives
import dev.tippi.mobile.machines.Message

/** The web UI of a pretend machine, and what else that machine answers. It says nothing to the rest. */
class FakeWebUI(html: String, private val answers: Map<String, Answer>) {
    class Answer(
        val content: String, val type: String = "text/plain", val status: Int = 200, val policy: String = "",
    )

    private val page = html.encodeToByteArray()
    private val list = WebUI(
        POLICY,
        listOf(WebUI.File("/index.html", "text/html", page.size, Primitives.sha256(page).toHexString())))

    fun serve(machine: FakeMachine) {
        machine.reply = { if (it is Message.Request) answer(it) else emptyList() }
    }

    private fun answer(request: Message.Request): List<Message> {
        val (answer, content) = when (request.path) {
            SavedUI.LIST_PATH -> Answer("", "application/json") to list.encoded()
            "/index.html" -> Answer("", "text/html") to page
            else -> {
                val answer = answers[request.path] ?: return emptyList()
                answer to answer.content.encodeToByteArray()
            }
        }
        val headers = mapOf("content-type" to answer.type, "content-security-policy" to answer.policy)
        return listOf(Message.Response(request.id, answer.status, headers, Message.Part(content)))
    }

    companion object {
        const val POLICY = "default-src 'self' 'unsafe-inline'; frame-src * data:; form-action *"
    }
}

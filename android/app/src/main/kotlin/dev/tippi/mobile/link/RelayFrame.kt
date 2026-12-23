package dev.tippi.mobile.link

import org.json.JSONObject

/** One JSON message to or from the relay. Which values it has depends on its type. */
class RelayFrame(val type: String, val id: Int? = null, private val values: Map<String, String> = emptyMap()) {
    constructor(type: String, vararg values: Pair<String, String>) : this(type, null, mapOf(*values))

    operator fun get(name: String): String? = values[name]

    fun device(name: String): DeviceID? = values[name]?.let(DeviceID::parse)

    fun withID(id: Int) = RelayFrame(type, id, values)

    fun encoded() = JSONObject(values).put("type", type).putOpt("id", id).toString()

    companion object {
        /** Returns null if the text isn't a message from a relay. */
        fun parse(text: String): RelayFrame? {
            val values = readJson(text) ?: return null
            return RelayFrame(values["type"] ?: return null, values["id"]?.toIntOrNull(), values)
        }

        // What this phone asks of the relay.

        fun join(host: DeviceID, invite: String) =
            RelayFrame("join", "host" to host.text, "invite" to invite)

        fun find(invite: String) = RelayFrame("find", "invite" to invite)

        fun confirm(peer: DeviceID) = RelayFrame("confirm", "peer" to peer.text)

        fun unpair(peer: DeviceID) = RelayFrame("unpair", "peer" to peer.text)

        fun send(to: DeviceID, envelope: Envelope) =
            RelayFrame("send", "to" to to.text, "payload" to envelope.bytes.base64URL)
    }
}

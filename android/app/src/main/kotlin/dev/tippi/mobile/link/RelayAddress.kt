package dev.tippi.mobile.link

import java.net.URI
import java.net.URISyntaxException
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** Where a relay is. Two addresses are the same relay if their hosts match. */
class RelayAddress private constructor(
    /** What a device signs to sign in: lower case, with the port unless it is the default. */
    val host: String,
    val connectURL: String,
) {
    override fun equals(other: Any?) = other is RelayAddress && other.host == host

    override fun hashCode() = host.hashCode()

    companion object {
        /**
         * Returns null unless it is an encrypted address. Messages are encrypted either way, but
         * without this the network would see who is talking to whom.
         */
        fun parse(text: String): RelayAddress? {
            val url = try {
                URI(text)
            } catch (_: URISyntaxException) {
                return null
            }
            val name = url.host?.lowercase()?.takeIf { it.isNotEmpty() && ':' !in it } ?: return null
            val isLocal = name == "localhost" || name == "127.0.0.1"
            if (url.scheme != "wss" && !(url.scheme == "ws" && isLocal)) return null
            val defaultPort = if (url.scheme == "wss") 443 else 80
            val host = if (url.port == -1 || url.port == defaultPort) name else "$name:${url.port}"
            // OkHttp is stricter about ports and long names, and it would throw while connecting.
            if ("https://$host".toHttpUrlOrNull() == null) return null
            return RelayAddress(host, "${url.scheme}://$host/v1/connect")
        }
    }
}

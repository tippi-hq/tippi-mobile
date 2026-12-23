package dev.tippi.mobile.link

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.trySendBlocking
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener

/** A WebSocket from OkHttp, because Android has none of its own. */
class SystemSocket(relay: RelayAddress, deviceID: DeviceID) : Socket {
    /** Only a few, so a relay that sends too much has to wait instead of filling up the memory. */
    private val messages = Channel<String>(capacity = 16)
    private val socket = client.newWebSocket(
        // The device ID goes beside the subprotocol, because proxies log addresses.
        Request.Builder().url(relay.connectURL)
            .header("Sec-WebSocket-Protocol", "tippi-relay.v1, ${deviceID.text}").build(),
        object : WebSocketListener() {
            // It fails only once the channel is closed, and then nobody wants the message.
            override fun onMessage(webSocket: WebSocket, text: String) {
                messages.trySendBlocking(text)
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(code, null)
                messages.close()
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                messages.close()
            }
        })

    override fun send(text: String) {
        // A failure closes the socket, and `receive` then says so.
        socket.send(text)
    }

    override suspend fun receive() = messages.receiveCatching().getOrNull()

    override fun close() {
        messages.close()
        socket.close(1000, null)
    }

    private companion object {
        /** It follows no redirects, because devices sign the host they meant to reach. */
        val client = OkHttpClient.Builder().followRedirects(false).build()
    }
}

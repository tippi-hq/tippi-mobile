package dev.tippi.mobile.link

import java.io.IOException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.trySendBlocking
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.Buffer
import okio.ForwardingSource

/** A WebSocket from OkHttp, because Android has none of its own. */
class SystemSocket(relay: RelayAddress, deviceID: DeviceID) : Socket {
    /** Only a few, so a relay that sends too many has to wait instead of filling up the memory. */
    private val messages = Channel<String>(capacity = 16)

    /** Bytes that came in since the last whole message. Only OkHttp's reading thread uses it. */
    private var unfinished = 0L
    private val socket = client.newBuilder().addInterceptor(::limit).build().newWebSocket(
        // The device ID goes beside the subprotocol, because proxies log addresses.
        Request.Builder().url(relay.connectURL)
            .header("Sec-WebSocket-Protocol", "tippi-relay.v1, ${deviceID.text}").build(),
        object : WebSocketListener() {
            // It fails only once the channel is closed, and then nobody wants the message.
            override fun onMessage(webSocket: WebSocket, text: String) {
                unfinished = 0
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

    /** Ends the connection when one message gets too large. OkHttp would read on until the memory is full. */
    private fun limit(chain: Interceptor.Chain): Response {
        // Without compression, because a small message could unpack to any size.
        val request = chain.request().newBuilder().removeHeader("Sec-WebSocket-Extensions").build()
        val response = chain.proceed(request)
        val connection = response.socket ?: return response
        val limited = object : ForwardingSource(connection.source) {
            override fun read(sink: Buffer, byteCount: Long): Long {
                val count = super.read(sink, byteCount)
                unfinished += count
                if (unfinished > LARGEST_MESSAGE) throw IOException("The message is too large")
                return count
            }
        }
        return response.newBuilder().removeHeader("Sec-WebSocket-Extensions")
            .socket(object : okio.Socket by connection {
                override val source = limited
            }).build()
    }

    private companion object {
        /** The same as on iPhone, and far more than the relay lets through. */
        const val LARGEST_MESSAGE = 1L shl 20

        /** It follows no redirects, because devices sign the host they meant to reach. */
        val client = OkHttpClient.Builder().followRedirects(false).build()
    }
}

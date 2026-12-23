package dev.tippi.mobile.link

import java.io.DataOutputStream
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.security.MessageDigest
import java.util.Base64
import kotlin.concurrent.thread
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

private const val TEXT = 0x81

/** A bare server that answers one WebSocket handshake, and then sends whatever bytes the test likes. */
private class Server(private val redirect: String? = null, private val talk: DataOutputStream.() -> Unit = {}) {
    private val listening = ServerSocket(0, 1, InetAddress.getByName("localhost"))
    val address = requireNotNull(RelayAddress.parse("ws://localhost:${listening.localPort}"))
    @Volatile var request = emptyList<String>()
        private set

    init {
        thread(isDaemon = true) {
            try {
                listening.accept().use { socket ->
                    val reader = socket.getInputStream().bufferedReader()
                    request = generateSequence { reader.readLine()?.takeIf { it.isNotEmpty() } }.toList()
                    DataOutputStream(socket.getOutputStream().buffered()).use { it.answer() }
                }
            } catch (_: IOException) {
                // The phone hung up, which is what some of these tests are about.
            }
        }
    }

    private fun DataOutputStream.answer() {
        if (redirect != null) return writeBytes("HTTP/1.1 302 Found\r\nLocation: $redirect\r\nContent-Length: 0\r\n\r\n")
        val key = request.first { it.startsWith("Sec-WebSocket-Key: ") }.substringAfter(": ")
        val digest = MessageDigest.getInstance("SHA-1")
            .digest((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").encodeToByteArray())
        writeBytes(
            "HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n" +
                "Sec-WebSocket-Extensions: permessage-deflate\r\n" +
                "Sec-WebSocket-Accept: ${Base64.getEncoder().encodeToString(digest)}\r\n\r\n")
        talk()
        flush()
        // Leaves the connection open until the phone has read it all.
        Thread.sleep(2000)
    }
}

/** The start of a frame whose length takes eight bytes. */
private fun DataOutputStream.writeHeader(kind: Int, length: Long) {
    writeByte(kind)
    writeByte(127)
    writeLong(length)
}

class SystemSocketTest {
    private val device = someone().deviceID

    private fun test(server: Server, work: suspend (SystemSocket) -> Unit) = runBlocking {
        val socket = SystemSocket(server.address, device)
        try {
            withTimeout(30_000) { work(socket) }
        } finally {
            socket.close()
        }
    }

    @Test
    fun messagesArrive() {
        val large = "x".repeat(900_000)
        val server = Server {
            repeat(3) {
                writeHeader(TEXT, large.length.toLong())
                writeBytes(large)
            }
        }
        test(server) { socket -> repeat(3) { assertEquals(large, socket.receive()) } }
        assertTrue("GET /v1/connect HTTP/1.1" in server.request)
        assertTrue("Sec-WebSocket-Protocol: tippi-relay.v1, ${device.text}" in server.request)
        assertFalse(server.request.any { "permessage-deflate" in it })
    }

    @Test
    fun aMessageThatIsTooLargeEndsTheConnection() = test(Server {
        writeHeader(TEXT, 1L shl 30)
        val some = ByteArray(1 shl 16)
        repeat(1 shl 14) { write(some) }
    }) { assertNull(it.receive()) }

    @Test
    fun aMessageInEndlessPiecesEndsTheConnection() = test(Server {
        val some = ByteArray(1 shl 16)
        // Text that isn't final, then continuations that aren't either.
        repeat(1 shl 14) {
            writeHeader(if (it == 0) 0x01 else 0x00, some.size.toLong())
            write(some)
        }
    }) { assertNull(it.receive()) }

    @Test
    fun aCompressedMessageEndsTheConnection() = test(Server {
        writeByte(0xc1)
        writeByte(7)
        write(byteArrayOf(-14, 72, -51, -55, -55, 7, 0))
    }) { assertNull(it.receive()) }

    @Test
    fun redirectsAreNotFollowed() {
        val elsewhere = Server()
        val server = Server(redirect = elsewhere.address.connectURL.replace("ws:", "http:"))
        test(server) { assertNull(it.receive()) }
        assertTrue(server.request.isNotEmpty())
        Thread.sleep(200)
        assertTrue(elsewhere.request.isEmpty())
    }
}

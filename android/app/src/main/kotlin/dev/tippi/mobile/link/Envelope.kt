package dev.tippi.mobile.link

/** What the relay carries between two devices: a version, a kind, a session ID and a body. */
class Envelope(val kind: Kind, val sessionID: ByteArray, val body: ByteArray = ByteArray(0)) {
    /** Each kind's number on the wire, and the protocol version that brought it. */
    enum class Kind(val number: Byte, val version: Byte) {
        Hello(1, 1),
        Reply(2, 1),
        Finish(3, 1),
        Welcome(4, 1),
        Record(5, 1),
        Reset(6, 1),
        CodeStart(7, 2),
        CodeAnswer(8, 2),
    }

    val bytes: ByteArray get() = header(kind, sessionID) + body

    companion object {
        const val MAX_LENGTH = 64 * 1024
        const val HEADER_LENGTH = 18

        /** Returns null if the bytes are malformed or from a version this app doesn't know. */
        fun parse(bytes: ByteArray): Envelope? {
            if (bytes.size !in HEADER_LENGTH..MAX_LENGTH) return null
            val kind = Kind.entries.find { it.number == bytes[1] } ?: return null
            if (bytes[0] != kind.version) return null
            return Envelope(kind, bytes.copyOfRange(2, HEADER_LENGTH), bytes.after(HEADER_LENGTH))
        }

        fun header(kind: Kind, sessionID: ByteArray) = byteArrayOf(kind.version, kind.number) + sessionID
    }
}

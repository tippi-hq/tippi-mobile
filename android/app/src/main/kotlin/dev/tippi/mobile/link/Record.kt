package dev.tippi.mobile.link

/** What is inside a record's encryption: a message, or a receipt for one. */
class Record(val type: Type, val messageID: ByteArray, val content: ByteArray = ByteArray(0)) {
    enum class Type(val number: Byte) { Message(0), Receipt(1) }

    val bytes: ByteArray get() = byteArrayOf(type.number) + messageID + content

    companion object {
        private const val HEADER_LENGTH = 17

        /** The largest message one device can send another through the relay. */
        const val MAX_CONTENT = Session.MAX_PLAINTEXT - HEADER_LENGTH

        /** Returns null if it isn't a kind of record this app knows. */
        fun parse(plaintext: ByteArray): Record? {
            if (plaintext.size < HEADER_LENGTH) return null
            val type = Type.entries.find { it.number == plaintext[0] } ?: return null
            return Record(type, plaintext.copyOfRange(1, HEADER_LENGTH), plaintext.after(HEADER_LENGTH))
        }
    }
}

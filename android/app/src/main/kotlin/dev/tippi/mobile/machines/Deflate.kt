package dev.tippi.mobile.machines

import java.io.ByteArrayOutputStream
import java.util.zip.DataFormatException
import java.util.zip.Deflater
import java.util.zip.DeflaterOutputStream
import java.util.zip.Inflater

/** Raw deflate (RFC 1951), which the link's messages use for content. */
object Deflate {
    fun pack(content: ByteArray): ByteArray {
        val deflater = Deflater(Deflater.DEFAULT_COMPRESSION, true)
        try {
            val packed = ByteArrayOutputStream()
            DeflaterOutputStream(packed, deflater).use { it.write(content) }
            return packed.toByteArray()
        } finally {
            deflater.end()
        }
    }

    /** Returns null if it is damaged, or unpacks to more than [limit] bytes. */
    fun unpack(packed: ByteArray, limit: Int): ByteArray? {
        val inflater = Inflater(true)
        try {
            val content = ByteArrayOutputStream()
            val piece = ByteArray(8192)
            inflater.setInput(packed)
            while (!inflater.finished()) {
                val count = inflater.inflate(piece)
                // It was cut off.
                if (count == 0 && !inflater.finished()) return null
                content.write(piece, 0, count)
                if (content.size() > limit) return null
            }
            return content.toByteArray().takeIf { it.isNotEmpty() }
        } catch (_: DataFormatException) {
            return null
        } finally {
            inflater.end()
        }
    }
}

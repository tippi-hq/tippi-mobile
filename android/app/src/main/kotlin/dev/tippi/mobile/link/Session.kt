package dev.tippi.mobile.link

import android.os.SystemClock
import java.nio.ByteBuffer
import java.security.GeneralSecurityException
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds

/** Time since the phone started. Unlike other clocks it can't be set, and it goes on during sleep. */
fun now(): Duration = SystemClock.elapsedRealtime().milliseconds

/** An encrypted conversation with one other device, with one key for each direction. */
class Session(
    val id: ByteArray,
    sending: ByteArray,
    receiving: ByteArray,
    private val startedAt: Duration = now(),
) {
    private val sending = SecretKeySpec(sending, "AES")
    private val receiving = SecretKeySpec(receiving, "AES")
    private var sent = 0L
    private var lastReceived = -1L

    /** Whether the devices should agree new keys before sending more. */
    fun isWornOut(now: Duration = now()) = now - startedAt >= MAX_AGE || sent >= MAX_RECORDS

    /** Encrypts one message into an envelope of the given kind. */
    fun seal(kind: Envelope.Kind, plaintext: ByteArray): Envelope {
        val counter = ByteBuffer.allocate(COUNTER_LENGTH).putLong(sent).array()
        sent += 1
        val sealed = cipher(Cipher.ENCRYPT_MODE, sending, counter, kind).doFinal(plaintext)
        return Envelope(kind, id, counter + sealed)
    }

    /** Returns null if the envelope was changed, replayed, reordered or made for something else. */
    fun open(envelope: Envelope): ByteArray? {
        if (envelope.body.size < COUNTER_LENGTH + TAG_LENGTH) return null
        val counter = envelope.body.first(COUNTER_LENGTH)
        // Counters above the largest Long come out negative. No honest device ever gets that far.
        val position = ByteBuffer.wrap(counter).getLong()
        if (position <= lastReceived) return null
        val plaintext = try {
            cipher(Cipher.DECRYPT_MODE, receiving, counter, envelope.kind)
                .doFinal(envelope.body, COUNTER_LENGTH, envelope.body.size - COUNTER_LENGTH)
        } catch (_: GeneralSecurityException) {
            return null
        }
        // Moved only after the check passes, so a forged counter can't block the real messages.
        lastReceived = position
        return plaintext
    }

    private fun cipher(mode: Int, key: SecretKeySpec, counter: ByteArray, kind: Envelope.Kind): Cipher =
        Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(mode, key, GCMParameterSpec(TAG_LENGTH * 8, ByteArray(4) + counter))
            updateAAD(Envelope.header(kind, id))
        }

    companion object {
        const val MAX_RECORDS = 1L shl 20
        val MAX_AGE = 1.hours
        private const val COUNTER_LENGTH = 8
        private const val TAG_LENGTH = 16

        /** The most plaintext one record can hold. */
        const val MAX_PLAINTEXT =
            Envelope.MAX_LENGTH - Envelope.HEADER_LENGTH - COUNTER_LENGTH - TAG_LENGTH
    }
}

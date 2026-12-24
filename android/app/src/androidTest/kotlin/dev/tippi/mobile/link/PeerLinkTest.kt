package dev.tippi.mobile.link

import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Two devices joined by a relay that an attacker controls. */
private class LinkedPair(private val scope: CoroutineScope) {
    class Side(var secret: ByteArray) {
        val identity = someone()
        lateinit var link: PeerLink
        val received = mutableListOf<String>()
    }

    private val secret = Primitives.random(32)
    val a = Side(secret)
    val b = Side(secret)

    /** What the relay does with each envelope from one side: pass on, change, repeat or drop. */
    var interfere: (envelope: Envelope, fromA: Boolean) -> List<Envelope> = { envelope, _ -> listOf(envelope) }

    init {
        restart(a)
        restart(b)
    }

    open class Handlers(private val pair: LinkedPair, private val side: Side) : PeerLink.Handlers {
        override fun secret(purpose: Purpose) = side.secret

        override fun transmit(envelope: Envelope, completion: Completion) {
            val isA = side === pair.a
            val passedOn = pair.interfere(envelope, isA)
            val other = if (isA) pair.b else pair.a
            // Later, as over a real network.
            pair.scope.launch {
                for (one in passedOn) other.link.receive(one)
                completion(null)
            }
        }

        override fun paired(pairSecret: ByteArray) {
            side.secret = pairSecret
        }

        override fun received(message: ByteArray, done: () -> Unit) {
            side.received += message.decodeToString()
            done()
        }
    }

    /** Gives a device a new link, as if its app had started again. */
    fun restart(side: Side, handlers: PeerLink.Handlers = Handlers(this, side)) {
        val other = if (side === a) b else a
        side.link = PeerLink(scope, side.identity, other.identity.deviceID, handlers)
    }

    suspend fun send(text: String, from: Side) =
        finished { from.link.send(text.encodeToByteArray(), it) }
}

private suspend fun settle() = delay(100.milliseconds)

private fun changed(envelope: Envelope): Envelope {
    val body = envelope.body.copyOf()
    body[body.lastIndex] = (body.last().toInt() xor 1).toByte()
    return Envelope(envelope.kind, envelope.sessionID, body)
}

class PeerLinkTest {
    private fun test(work: suspend CoroutineScope.(LinkedPair) -> Unit) =
        onMain { scope -> scope.work(LinkedPair(scope)) }

    @Test
    fun messagesGoBothWays() = test { pair ->
        pair.send("hello", pair.a)
        pair.send("hi", pair.b)
        assertEquals(listOf("hello"), pair.b.received)
        assertEquals(listOf("hi"), pair.a.received)
    }

    @Test
    fun messagesSentAtOnceArriveInOrder() = test { pair ->
        val sent = List(50) { it.toString() }
        var arrived = 0
        for (text in sent) pair.a.link.send(text.encodeToByteArray()) { if (it == null) arrived += 1 }
        pair.send("last", pair.a)
        assertEquals(sent + "last", pair.b.received)
        assertEquals(50, arrived)
    }

    @Test
    fun bothDevicesCanStartAtOnce() = onMain { scope ->
        repeat(20) {
            val pair = LinkedPair(scope)
            val one = scope.async { pair.send("from a", pair.a) }
            val other = scope.async { pair.send("from b", pair.b) }
            one.await()
            other.await()
            assertEquals(listOf("from b"), pair.a.received)
            assertEquals(listOf("from a"), pair.b.received)
        }
    }

    @Test
    fun messagesHaveALimit() = test { pair ->
        val largest = "x".repeat(Record.MAX_CONTENT)
        pair.send(largest, pair.a)
        assertEquals(listOf(largest), pair.b.received)
        assertFails(LinkError.TooLarge) { pair.send(largest + "x", pair.a) }
    }

    @Test
    fun messagesGetThroughAfterTheOtherRestarts() = test { pair ->
        pair.send("before", pair.a)
        pair.restart(pair.b)
        assertFails(LinkError.SessionLost) { pair.send("lost", pair.a) }
        pair.send("after", pair.a)
        assertEquals(listOf("before", "after"), pair.b.received)
    }

    @Test
    fun messagesFailWhenTheRelayCannotPassThemOn() = test { pair ->
        pair.restart(pair.a, object : LinkedPair.Handlers(pair, pair.a) {
            override fun transmit(envelope: Envelope, completion: Completion) = completion(LinkError.Offline)
        })
        assertFails(LinkError.Offline) { pair.send("hello", pair.a) }
    }

    @Test
    fun theSenderHearsOnlyOnceTheAppHasTheMessage() = test { pair ->
        var finish: (() -> Unit)? = null
        pair.restart(pair.b, object : LinkedPair.Handlers(pair, pair.b) {
            override fun received(message: ByteArray, done: () -> Unit) {
                finish = done
            }
        })
        var heard = false
        pair.a.link.send(byteArrayOf(1)) { heard = true }
        until { finish != null }
        settle()
        assertFalse(heard)
        finish?.invoke()
        until { heard }
    }

    @Test
    fun aNewSessionIsAgreedAfterAnHour() {
        val start = 5.seconds
        val session = Session(ByteArray(16), ByteArray(32), ByteArray(32), start)
        assertFalse(session.isWornOut(start + 3599.seconds))
        assertTrue(session.isWornOut(start + 3600.seconds))
    }

    @Test
    fun disposingEndsEverythingThatWaits() = test { pair ->
        pair.interfere = { _, _ -> emptyList() }
        val failures = mutableListOf<LinkError?>()
        repeat(2) { pair.a.link.send(byteArrayOf(1)) { failures += it } }
        pair.a.link.dispose(LinkError.NotPaired)
        assertEquals(listOf<LinkError?>(LinkError.NotPaired, LinkError.NotPaired), failures)
    }

    // An attacker who controls the relay

    @Test
    fun theRelayCannotReplayMessages() = test { pair ->
        pair.interfere = { envelope, _ ->
            if (envelope.kind == Envelope.Kind.Record) listOf(envelope, envelope) else listOf(envelope)
        }
        pair.send("pay once", pair.a)
        settle()
        assertEquals(listOf("pay once"), pair.b.received)
    }

    @Test
    fun theRelayCannotReplayAWholeConversation() = test { pair ->
        val recorded = mutableListOf<Envelope>()
        pair.interfere = { envelope, fromA ->
            if (fromA) recorded += envelope
            listOf(envelope)
        }
        pair.send("pay once", pair.a)
        pair.restart(pair.b)
        for (envelope in recorded.toList()) pair.b.link.receive(envelope)
        settle()
        assertEquals(listOf("pay once"), pair.b.received)
    }

    @Test
    fun theRelayCannotChangeAnything() {
        val kinds = listOf(
            Envelope.Kind.Hello, Envelope.Kind.Reply, Envelope.Kind.Finish, Envelope.Kind.Welcome,
            Envelope.Kind.Record)
        for (kind in kinds) test { pair ->
            var hasChanged = false
            pair.interfere = { envelope, _ ->
                if (envelope.kind == kind) hasChanged = true
                listOf(if (envelope.kind == kind) changed(envelope) else envelope)
            }
            var succeeded = false
            pair.a.link.send(byteArrayOf(1)) { if (it == null) succeeded = true }
            until { hasChanged }
            settle()
            assertFalse("$kind", succeeded)
            assertTrue("$kind", pair.b.received.isEmpty())
        }
    }

    @Test
    fun theWrongSecretDoesNotConnect() = test { pair ->
        pair.a.secret = Primitives.random(32)
        var hasAnswered = false
        pair.interfere = { envelope, fromA ->
            if (!fromA) hasAnswered = true
            listOf(envelope)
        }
        var succeeded = false
        pair.a.link.connect(Purpose.Session) { if (it == null) succeeded = true }
        until { hasAnswered }
        settle()
        assertFalse(succeeded)
    }

    @Test
    fun nobodyCanStartAPairingWithThisPhone() = test { pair ->
        var replies = 0
        pair.interfere = { envelope, fromA ->
            if (!fromA) replies += 1
            listOf(envelope)
        }
        pair.a.link.connect(Purpose.Pairing) {}
        settle()
        assertEquals(0, replies)
    }
}

package dev.tippi.mobile.link

import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

private class Secrets : PeerSecrets {
    val all = mutableMapOf<DeviceID, ByteArray>()
    var isFull = false

    override fun secret(peer: DeviceID) = all[peer]

    override fun save(secret: ByteArray, peer: DeviceID, relay: RelayAddress) {
        if (isFull) throw LinkException(LinkError.StorageFailed)
        all[peer] = secret
    }

    override fun delete(peer: DeviceID) {
        all -= peer
    }
}

class DeviceLinkTest {
    private val identity = someone()
    private val secrets = Secrets()

    private suspend fun connect(
        scope: CoroutineScope, relay: Socket, onClosed: () -> Unit = {},
    ): DeviceLink {
        val address = requireNotNull(RelayAddress.parse("wss://relay.example.com"))
        val handlers = object : DeviceLink.Handlers {
            override fun onMessage(from: DeviceID, message: ByteArray, done: () -> Unit) = done()
            override fun onUnpaired(peer: DeviceID) = Unit
            override fun onClosed() = onClosed()
        }
        return DeviceLink.connect(scope, address, identity, secrets, handlers, relay)
    }

    private fun code(text: String) = requireNotNull(PairingCode.parse(text))

    private fun found(frame: RelayFrame, relay: FakeRelay) =
        relay.tell(RelayFrame("found", frame.id, mapOf("host" to FakeRelay.stranger.text)))

    @Test
    fun addressesMustBeEncryptedAndPossible() {
        val refused = listOf(
            "ws://relay.example.com", "https://relay.example.com", "relay.example.com", "wss://",
            "wss://relay.example.com:99999", "wss://${"a".repeat(64)}.example.com")
        for (text in refused) assertNull(text, RelayAddress.parse(text))
    }

    @Test
    fun aCodeForAnotherRelayIsRefused() = onMain { scope ->
        val relay = FakeRelay { _, _ -> }
        val link = connect(scope, relay)
        assertFails(LinkError.DifferentRelay) { link.pair(FakeMachine().code("other.example.com")) }
        assertTrue(relay.frames.isEmpty())
    }

    @Test
    fun theRelayGetsOneGuessAtATypedCode() = onMain { scope ->
        val answer: Answer = { frame, relay ->
            if (frame.type == "find") found(frame, relay) else relay.ok(frame)
            if (frame.type == "send") {
                val start = requireNotNull(frame["payload"]?.fromBase64URL()?.let(Envelope::parse))
                relay.pass(
                    Envelope(Envelope.Kind.CodeAnswer, start.sessionID, Primitives.random(64)),
                    FakeRelay.stranger)
            }
        }
        val first = FakeRelay(answer = answer)
        val link = connect(scope, first)
        assertFails(LinkError.CodeWrong) { link.pair(code("HOSTI-LEONE")) }
        assertEquals(1, first.count("unpair"))
        // The same code again, even after a new connection.
        val second = FakeRelay(answer = answer)
        val again = connect(scope, second)
        assertFails(LinkError.CodeUnknown) { again.pair(code("h0st1 leone")) }
        assertTrue(second.frames.isEmpty())
        assertTrue(secrets.all.isEmpty())
    }

    @Test
    fun pairingEndsAtOnceWhenTheConnectionDrops() = onMain { scope ->
        var closed = 0
        val relay = FakeRelay { frame, relay ->
            if (frame.type == "find") found(frame, relay) else {
                relay.ok(frame)
                relay.close()
            }
        }
        val link = connect(scope, relay) { closed += 1 }
        assertFails(LinkError.Closed) { link.pair(code("DROPP-EDOUT")) }
        assertEquals(1, closed)
    }

    @Test
    fun anOldPairingOutlivesOnlyARefusal() = onMain { scope ->
        val endings = listOf(null to LinkError.Closed, "invite_invalid" to LinkError.CodeUnknown)
        for ((refusal, error) in endings) {
            val relay = FakeRelay { frame, relay ->
                if (refusal == null) relay.close() else relay.refuse(frame, refusal)
            }
            val mac = FakeMachine()
            secrets.all[mac.id] = byteArrayOf(1)
            assertFails(error) { connect(scope, relay).pair(mac.code()) }
            assertEquals(refusal != null, mac.id in secrets.all)
        }
    }

    @Test
    fun aPairingThatCannotBeSavedIsUndone() = onMain { scope ->
        val mac = FakeMachine()
        val relay = FakeRelay { frame, relay -> mac.answer(frame, relay, identity.deviceID) }
        val link = connect(scope, relay)
        secrets.isFull = true
        assertFails(LinkError.StorageFailed) { link.pair(mac.code()) }
        assertFalse(mac.isPaired)
        assertEquals(0, relay.count("confirm"))
    }

    @Test
    fun onlyOnePairingRunsAtATime() = onMain { scope ->
        val relay = FakeRelay { _, _ -> }
        val link = connect(scope, relay)
        val first = scope.async { link.pair(code("FIRST-ONEIN")) }
        until { relay.frames.isNotEmpty() }
        assertFails(LinkError.Busy) { link.pair(code("SECON-DONEX")) }
        link.close()
        assertFails(LinkError.Closed) { first.await() }
    }

    @Test
    fun aPeerThatUnpairsIsForgotten() = onMain { scope ->
        val relay = FakeRelay { _, _ -> }
        secrets.all[FakeRelay.stranger] = byteArrayOf(1)
        connect(scope, relay)
        relay.tell(RelayFrame("unpaired", "peer" to FakeRelay.stranger.text))
        until { secrets.all.isEmpty() }
    }

    @Test
    fun strangersGetNoAnswer() = onMain { scope ->
        val relay = FakeRelay { _, _ -> }
        connect(scope, relay)
        relay.pass(Envelope(Envelope.Kind.Record, ByteArray(16)), FakeRelay.stranger)
        delay(50.milliseconds)
        assertTrue(relay.frames.isEmpty())
    }

    @Test
    fun aRelayThatMakesNoSenseIsLeft() = onMain { scope ->
        val nonsense = listOf(
            "{}", "nonsense", """{"type":"new"}""", """{"type":"message","from":"x","payload":""}""",
            """{"type":"\uZZZZ"}""", """{"type":"error","id":-1,"cod":"x"}/}""",
            "[".repeat(100_000))
        for (text in nonsense) {
            var closed = false
            val relay = FakeRelay { _, _ -> }
            connect(scope, relay) { closed = true }
            relay.tell(text)
            until { closed }
        }
    }

    @Test
    fun requestsAreSpreadOut() = onMain { scope ->
        val relay = FakeRelay { frame, relay -> relay.ok(frame) }
        val link = connect(scope, relay)
        val start = now()
        repeat(150) { scope.launch { link.unpair(FakeRelay.stranger) } }
        until { relay.frames.size >= 99 }
        delay(200.milliseconds)
        // 99 at once, then 40 each second.
        val allowed = 100 + (now() - start).inWholeMilliseconds * 40 / 1000
        assertTrue("${relay.frames.size} of $allowed", relay.frames.size in 99..allowed)
    }

    @Test
    fun onlySoManyRequestsCanWait() = onMain { scope ->
        val link = connect(scope, FakeRelay { _, _ -> })
        var refused = 0
        repeat(1500) {
            scope.launch {
                try {
                    link.unpair(FakeRelay.stranger)
                } catch (failure: LinkException) {
                    if (failure.error == LinkError.Busy) refused += 1
                }
            }
        }
        until { refused >= 300 }
    }

    @Test
    fun relayErrorsAreRead() = onMain { scope ->
        val expected = mapOf(
            "offline" to LinkError.Offline, "not_paired" to LinkError.NotPaired,
            "invite_invalid" to LinkError.CodeUnknown, "too_many_peers" to LinkError.TooManyPeers,
            "too_many_finds" to LinkError.TooManyFinds, "StorageFailed" to LinkError.Refused,
            "" to LinkError.Refused)
        for ((code, error) in expected) {
            val link = connect(scope, FakeRelay { frame, relay -> relay.refuse(frame, code) })
            assertFails(error) { link.unpair(FakeRelay.stranger) }
        }
    }

    @Test
    fun aSilentRelayIsNotWaitedForForever() = onMain { scope ->
        val link = connect(scope, FakeRelay { _, _ -> })
        val answer = scope.async { link.unpair(FakeRelay.stranger) }
        val mac = FakeMachine()
        secrets.all[mac.id] = byteArrayOf(1)
        val forgetful = connect(
            scope, FakeRelay { frame, relay -> if (frame.type != "join") relay.ok(frame) })
        val pairing = scope.async { forgetful.pair(mac.code()) }
        assertFails(LinkError.Timeout) { connect(scope, FakeRelay(isSilent = true) { _, _ -> }) }
        assertFails(LinkError.Timeout) { answer.await() }
        assertFails(LinkError.Timeout) { pairing.await() }
        assertTrue(secrets.all.isEmpty())
    }

    @Test
    fun aRelayMustChallengeProperly() = onMain { scope ->
        val relay = FakeRelay(isSilent = true) { _, _ -> }
        relay.tell(RelayFrame("challenge", "nonce" to ByteArray(16).base64URL))
        assertFails(LinkError.SignInFailed) { connect(scope, relay) }
        assertFalse(relay.hasSignedIn)
    }

    @Test
    fun aRelayThatNeverStopsDoesNotFreezeTheScreen() = onMain { scope ->
        val relay = FakeRelay { _, _ -> }
        var received = 0
        val endless = object : Socket by relay {
            // Never waits after the two messages of signing in, because there is always another one.
            override suspend fun receive(): String? {
                received += 1
                return when {
                    received <= 2 -> relay.receive()
                    received < 100_000 -> """{"type":"joined"}"""
                    else -> null
                }
            }
        }
        connect(scope, endless)
        // Another turn on the main thread, such as drawing the screen, comes long before the end.
        scope.launch {}.join()
        assertTrue("$received", received < 1000)
    }
}

package dev.tippi.mobile.link

import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProtocolTest {
    private val vectors = vectors("v1")
    private val initiator = identity("initiator")
    private val responder = identity("responder")
    private val handshakes = vectors.list("handshakes")

    private fun identity(role: String) =
        requireNotNull(Identity.of(vectors.getJSONObject(role).raw("seed")))

    @Test
    fun identitiesMatch() {
        for ((role, identity) in listOf("initiator" to initiator, "responder" to responder)) {
            val expected = vectors.getJSONObject(role)
            assertArrayEquals(expected.raw("publicKey"), identity.publicKey)
            assertEquals(expected.getString("deviceId"), identity.deviceID.text)
        }
    }

    @Test
    fun relaySignInMatches() {
        for (vector in vectors.list("relaySignIns")) {
            assertEquals(
                vector.getString("host"), RelayAddress.parse(vector.getString("relayUrl"))?.host)
            assertArrayEquals(
                vector.raw("signature"),
                initiator.signIn(vector.getString("host"), vector.raw("nonce")))
        }
    }

    @Test
    fun scannedCodeMatches() {
        val vector = vectors.getJSONObject("pairingCode")
        val code = requireNotNull(ScannedCode.parse(vector.getString("link")))
        assertEquals(RelayAddress.parse(vector.getString("relayUrl")), code.relay)
        assertEquals(vector.getString("host"), code.host.text)
        assertArrayEquals(vector.raw("secret"), code.secret)
        assertEquals(vector.getString("inviteId"), code.invite)
        for (refused in vector.list("refused")) {
            assertNull(refused.getString("why"), PairingCode.parse(refused.getString("link")))
        }
    }

    @Test
    fun handshakesMatchOnBothSides() {
        for (vector in handshakes) {
            val starting = start(vector)
            assertArrayEquals(vector.raw("hello"), starting.hello.bytes)
            val answering = requireNotNull(answer(vector, vector.envelope("hello")))
            assertArrayEquals(vector.raw("reply"), answering.reply.bytes)
            assertArrayEquals(
                vector.raw("finish"), starting.finish(vector.envelope("reply"))?.bytes)
            val (answered, welcome) =
                requireNotNull(answering.complete(vector.envelope("finish")))
            assertArrayEquals(vector.raw("welcome"), welcome.bytes)
            assertArrayEquals(vector.raw("pairSecret"), answered.pairSecret)
            val started = starting.complete(vector.envelope("welcome"))
            assertArrayEquals(vector.raw("pairSecret"), started?.pairSecret)
        }
    }

    @Test
    fun handshakesRefuseWhatTheyShould() {
        for (vector in handshakes) {
            for (refused in vector.list("refusedHellos")) {
                assertNull(refused.getString("why"), answer(vector, refused.envelope()))
            }
            for (refused in vector.list("refusedReplies")) {
                assertNull(refused.getString("why"), start(vector).finish(refused.envelope()))
            }
            for (refused in vector.list("refusedFinishes")) {
                val answering = requireNotNull(answer(vector, vector.envelope("hello")))
                assertNull(refused.getString("why"), answering.complete(refused.envelope()))
            }
            for (refused in vector.list("refusedWelcomes")) {
                val starting = start(vector)
                assertNotNull(starting.finish(vector.envelope("reply")))
                assertNull(refused.getString("why"), starting.complete(refused.envelope()))
            }
        }
    }

    @Test
    fun recordsMatch() {
        for (direction in listOf("fromInitiator", "fromResponder")) {
            val records = vectors.getJSONObject("records").getJSONObject(direction)
            val session = receivingSession(direction == "fromInitiator")
            assertAccepted(records.list("accepted"), session)
            for (refused in records.list("refused")) {
                assertNull(refused.getString("why"), session.open(refused.envelope()))
            }
            // What was refused must not stop the real ones.
            assertAccepted(records.list("acceptedAfterRefused"), session)
            for (malformed in records.list("malformed")) {
                val plaintext = requireNotNull(session.open(malformed.envelope()))
                assertNull(malformed.getString("why"), Record.parse(plaintext))
            }
        }
    }

    @Test
    fun envelopesMatch() {
        val reset = vectors.envelope("reset")
        assertEquals(Envelope.Kind.Reset, reset.kind)
        assertTrue(reset.body.isEmpty())
        for (malformed in vectors.list("malformedEnvelopes")) {
            assertNull(malformed.getString("why"), Envelope.parse(malformed.raw("envelope")))
        }
    }

    private fun assertAccepted(records: List<JSONObject>, session: Session) {
        for (vector in records) {
            val plaintext = requireNotNull(session.open(vector.envelope()))
            val record = requireNotNull(Record.parse(plaintext))
            assertEquals(vector.getInt("type"), record.type.number.toInt())
            assertArrayEquals(vector.raw("messageId"), record.messageID)
            assertArrayEquals(vector.raw("content"), record.content)
        }
    }

    private fun receivingSession(fromInitiator: Boolean): Session {
        val vector = handshakes.first { it.getInt("purpose") == 2 }
        val established = if (fromInitiator) {
            answer(vector, vector.envelope("hello"))?.complete(vector.envelope("finish"))?.first
        } else {
            val starting = start(vector)
            starting.finish(vector.envelope("reply"))
            starting.complete(vector.envelope("welcome"))
        }
        return requireNotNull(established).session
    }

    private fun start(vector: JSONObject) = Initiator(
        context(vector, initiator, responder), vector.raw("sessionId"), vector.raw("kemSeed"))

    private fun answer(vector: JSONObject, hello: Envelope) = Responder.answer(
        context(vector, responder, initiator), hello, vector.raw("encapsulationSeed"))

    private fun context(vector: JSONObject, identity: Identity, peer: Identity) = HandshakeContext(
        identity, peer.deviceID, Purpose.entries.first { it.number.toInt() == vector.getInt("purpose") },
        vector.raw("sharedSecret"))
}

class TypedCodeTest {
    private val vectors = vectors("v2")

    @Test
    fun codesAreReadTheSameWay() {
        for (text in vectors.texts("sameCode") + vectors.getString("code")) {
            val code = requireNotNull(TypedCode.parse(text)) { text }
            assertEquals(vectors.getString("name"), code.name)
            assertEquals(vectors.getString("secret"), code.secret)
            assertEquals(vectors.getString("inviteId"), code.invite)
        }
        for (text in vectors.texts("notCodes")) assertNull(text, PairingCode.parse(text))
        // The sign for kelvin looks like a K, and some ways to change case make it one.
        assertNull(TypedCode.parse("\u212AQOMX-WITPB"))
    }

    @Test
    fun theDashIsAddedWhileTyping() {
        val typed = listOf(
            listOf("KQOm", "KQO", "KQOM"), listOf("KQOMx", "KQOM", "KQOMX-"),
            listOf("KQOMX--", "KQOMX-", "KQOMX-"), listOf("KQOMX-w", "KQOMX-", "KQOMX-W"),
            listOf("0", "", "O"), listOf("kqomx witpb", "", "KQOMX-WITPB"),
            // Deleting, with the dash and the letter before it going together.
            listOf("KQOMX-", "KQOMX-W", "KQOMX-"), listOf("KQOMX", "KQOMX-", "KQOM"),
            listOf("KQO", "KQOM", "KQO"),
            // The dash stays where it is after a change in the middle.
            listOf("KQMX-WI", "KQOMX-WI", "KQMX-WI"), listOf("KQoMX-WI", "KQMX-WI", "KQOMX-WI"),
            // What can't become a code is left alone.
            listOf("tippi://pair?v=1", "", "tippi://pair?v=1"),
            listOf("KQOMX-WITPBC", "KQOMX-WITPB", "KQOMX-WITPBC"), listOf("KQOM8", "KQOM", "KQOM8"))
        for ((text, before, shown) in typed) assertEquals(shown, TypedCode.whileTyping(text, before))
    }

    @Test
    fun exchangeMatches() {
        val vector = vectors.getJSONObject("exchange")
        val exchange = requireNotNull(
            CodeExchange.of(
                requireNotNull(TypedCode.parse(vectors.getString("code"))),
                typing = requireNotNull(DeviceID.parse(vectors.getString("typingDeviceId"))),
                showing = requireNotNull(DeviceID.parse(vectors.getString("showingDeviceId"))),
                sessionID = vector.raw("sessionId"),
                random = vector.raw("typingScalar")))
        assertArrayEquals(vector.raw("start"), exchange.start.bytes)
        assertArrayEquals(vector.raw("sharedSecret"), exchange.finish(vector.envelope("answer")))
        for (refused in vector.list("refusedAnswers")) {
            assertNull(refused.getString("why"), exchange.finish(refused.envelope()))
        }
    }
}

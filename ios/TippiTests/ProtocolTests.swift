import Foundation
import Testing

@testable import Tippi

@Suite struct ProtocolTests {
  let vectors: Vectors
  let initiator, responder: Identity

  init() throws {
    vectors = try load(Vectors.self, from: "v1")
    initiator = try #require(Identity(seed: vectors.initiator.seed.bytes))
    responder = try #require(Identity(seed: vectors.responder.seed.bytes))
  }

  @Test func identitiesMatch() {
    for (identity, expected) in [(initiator, vectors.initiator), (responder, vectors.responder)] {
      #expect(identity.publicKey == expected.publicKey.bytes)
      #expect(identity.deviceID.text == expected.deviceId)
    }
  }

  @Test func relaySignInMatches() {
    for vector in vectors.relaySignIns {
      let signature = initiator.signIn(host: vector.host, nonce: vector.nonce.bytes)
      #expect(signature == vector.signature.bytes)
    }
  }

  @Test func scannedCodeMatches() throws {
    let vector = vectors.pairingCode
    let code = try #require(ScannedCode(vector.link))
    #expect(code.relay.absoluteString == vector.relayUrl)
    #expect(code.host.text == vector.host)
    #expect(code.secret == vector.secret.bytes)
    #expect(code.invite == vector.inviteId)
    for refused in vector.refused {
      #expect(PairingCode(refused.link) == nil, "\(refused.why)")
    }
  }

  @Test func handshakesMatchOnBothSides() throws {
    for vector in vectors.handshakes {
      var starting = try start(vector)
      #expect(starting.hello.bytes == vector.hello.bytes)
      let answering = try #require(try answer(vector, vector.hello))
      #expect(answering.reply.bytes == vector.reply.bytes)
      #expect(try starting.finish(envelope(vector.reply))?.bytes == vector.finish.bytes)
      let answered = try #require(try answering.complete(envelope(vector.finish)))
      #expect(answered.welcome.bytes == vector.welcome.bytes)
      #expect(answered.established.pairSecret == vector.pairSecret.bytes)
      let started = try #require(starting.complete(try envelope(vector.welcome)))
      #expect(started.pairSecret == vector.pairSecret.bytes)
    }
  }

  @Test func handshakesRefuseWhatTheyShould() throws {
    for vector in vectors.handshakes {
      for refused in vector.refusedHellos {
        #expect(try answer(vector, refused.envelope) == nil, "\(refused.why)")
      }
      for refused in vector.refusedReplies {
        var starting = try start(vector)
        #expect(try starting.finish(envelope(refused.envelope)) == nil, "\(refused.why)")
      }
      for refused in vector.refusedFinishes {
        let answering = try #require(try answer(vector, vector.hello))
        #expect(try answering.complete(envelope(refused.envelope)) == nil, "\(refused.why)")
      }
      for refused in vector.refusedWelcomes {
        var starting = try start(vector)
        _ = try #require(try starting.finish(envelope(vector.reply)))
        #expect(starting.complete(try envelope(refused.envelope)) == nil, "\(refused.why)")
      }
    }
  }

  @Test(arguments: [true, false]) func recordsMatch(fromInitiator: Bool) throws {
    let records =
      fromInitiator ? vectors.records.fromInitiator : vectors.records.fromResponder
    let session = try receivingSession(fromInitiator: fromInitiator)
    try expectAccepted(records.accepted, by: session)
    for refused in records.refused {
      #expect(session.open(try envelope(refused.envelope)) == nil, "\(refused.why)")
    }
    // What was refused must not stop the real ones.
    try expectAccepted(records.acceptedAfterRefused, by: session)
    for malformed in records.malformed {
      let plaintext = try #require(session.open(try envelope(malformed.envelope)))
      #expect(Record(plaintext) == nil, "\(malformed.why)")
    }
  }

  @Test func envelopesMatch() throws {
    let reset = try envelope(vectors.reset)
    #expect(reset.kind == .reset && reset.body.isEmpty)
    for malformed in vectors.malformedEnvelopes {
      #expect(Envelope(malformed.envelope.bytes) == nil, "\(malformed.why)")
    }
  }

  private func expectAccepted(_ records: [Vectors.Record], by session: Session) throws {
    for vector in records {
      let plaintext = try #require(session.open(try envelope(vector.envelope)))
      let record = try #require(Record(plaintext))
      #expect(record.type.rawValue == vector.type)
      #expect(record.messageID == vector.messageId.bytes)
      #expect(record.content == vector.content.bytes)
    }
  }

  private func receivingSession(fromInitiator: Bool) throws -> Session {
    let vector = try #require(vectors.handshakes.first { $0.purpose == 2 })
    if fromInitiator {
      let answering = try #require(try answer(vector, vector.hello))
      return try #require(try answering.complete(envelope(vector.finish))).established.session
    }
    var starting = try start(vector)
    _ = try starting.finish(envelope(vector.reply))
    return try #require(starting.complete(try envelope(vector.welcome))).session
  }

  private func start(_ vector: Vectors.Handshake) throws -> Initiator {
    let context = try context(vector, identity: initiator, peer: responder)
    return try #require(
      Initiator(context, sessionID: vector.sessionId.bytes, kemSeed: vector.kemSeed.bytes))
  }

  private func answer(_ vector: Vectors.Handshake, _ hello: Raw) throws -> Responder? {
    let context = try context(vector, identity: responder, peer: initiator)
    return Responder(
      context, hello: try envelope(hello), encapsulationSeed: vector.encapsulationSeed.bytes)
  }

  private func context(
    _ vector: Vectors.Handshake, identity: Identity, peer: Identity
  ) throws -> HandshakeContext {
    HandshakeContext(
      identity: identity, peer: peer.deviceID,
      purpose: try #require(Purpose(rawValue: vector.purpose)),
      sharedSecret: vector.sharedSecret.bytes)
  }

  private func envelope(_ raw: Raw) throws -> Envelope { try #require(Envelope(raw.bytes)) }
}

@Suite struct TypedCodeTests {
  let vectors: TypedCodeVectors

  init() throws { vectors = try load(TypedCodeVectors.self, from: "v2") }

  @Test func codesAreReadTheSameWay() throws {
    for text in [vectors.code] + vectors.sameCode {
      let code = try #require(TypedCode(text), "\(text)")
      #expect(code.name == vectors.name && code.secret == vectors.secret)
      #expect(code.invite == vectors.inviteId)
    }
    for text in vectors.notCodes { #expect(PairingCode(text) == nil, "\(text)") }
    // Swift takes the sign for kelvin to be equal to K.
    #expect(TypedCode("\u{212A}" + "QOMX-WITPB") == nil)
  }

  @Test(arguments: [
    ("KQOm", "KQO", "KQOM"), ("KQOMx", "KQOM", "KQOMX-"), ("KQOMX--", "KQOMX-", "KQOMX-"),
    ("KQOMX-w", "KQOMX-", "KQOMX-W"), ("0", "", "O"), ("kqomx witpb", "", "KQOMX-WITPB"),
    // Deleting, with the dash and the letter before it going together.
    ("KQOMX-", "KQOMX-W", "KQOMX-"), ("KQOMX", "KQOMX-", "KQOM"), ("KQO", "KQOM", "KQO"),
    // The dash stays where it is after a change in the middle.
    ("KQMX-WI", "KQOMX-WI", "KQMX-WI"), ("KQoMX-WI", "KQMX-WI", "KQOMX-WI"),
    // What can't become a code is left alone.
    ("tippi://pair?v=1", "", "tippi://pair?v=1"),
    ("KQOMX-WITPBC", "KQOMX-WITPB", "KQOMX-WITPBC"), ("KQOM8", "KQOM", "KQOM8"),
  ])
  func theDashIsAddedWhileTyping(text: String, before: String, shown: String) {
    #expect(TypedCode.whileTyping(text, after: before) == shown)
  }

  @Test func exchangeMatches() throws {
    let exchange = try makeExchange()
    #expect(exchange.start.bytes == vectors.exchange.start.bytes)
    let answer = try #require(Envelope(vectors.exchange.answer.bytes))
    #expect(exchange.finish(answer) == vectors.exchange.sharedSecret.bytes)
    for refused in vectors.exchange.refusedAnswers {
      let answer = try #require(Envelope(refused.envelope.bytes))
      #expect(exchange.finish(answer) == nil, "\(refused.why)")
    }
  }

  private func makeExchange() throws -> CodeExchange {
    let code = try #require(TypedCode(vectors.code))
    let typing = try #require(DeviceID(vectors.typingDeviceId))
    let showing = try #require(DeviceID(vectors.showingDeviceId))
    return try #require(
      CodeExchange(
        code, typing: typing, showing: showing, sessionID: vectors.exchange.sessionId.bytes,
        random: vectors.exchange.typingScalar.bytes))
  }
}

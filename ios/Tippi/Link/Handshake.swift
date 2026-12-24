import CryptoKit

/// What a handshake is for. Pairing proves both sides know the pairing code's secret. A session
/// proves both know the secret that pairing left behind.
enum Purpose: UInt8, Sendable {
  case pairing = 1
  case session

  /// Reads what a hello is for, before deciding which secret to answer it with.
  init?(hello: Envelope) {
    guard hello.body.count == 1 + Primitives.kemPublicKeyLength else { return nil }
    self.init(rawValue: hello.body[0])
  }
}

/// Who is taking part, and the secret they already share.
struct HandshakeContext: Sendable {
  let identity: Identity
  let peer: DeviceID
  let purpose: Purpose
  let sharedSecret: Bytes
}

/// What both sides end up with.
struct Established {
  let session: Session
  /// A new secret only these two devices know. After pairing, both keep it for later sessions.
  let pairSecret: Bytes
}

/// The side that starts a handshake.
struct Initiator {
  let context: HandshakeContext
  let sessionID: Bytes
  private let publicKey: Bytes
  private let secretKey: Bytes
  private(set) var established: Established?

  /// Only the test vectors bring their own one-time values.
  init?(
    _ context: HandshakeContext, sessionID: Bytes = Primitives.random(16),
    kemSeed: Bytes = Primitives.random(32)
  ) {
    guard let keys = Primitives.kemKeyPair(seed: kemSeed) else { return nil }
    self.context = context
    self.sessionID = sessionID
    (publicKey, secretKey) = keys
  }

  var hello: Envelope {
    Envelope(.hello, sessionID: sessionID, body: [context.purpose.rawValue] + publicKey)
  }

  /// Checks the reply is from the expected device. Returns the finish message to send back.
  mutating func finish(_ reply: Envelope) throws -> Envelope? {
    guard established == nil,
      reply.body.count == Primitives.kemCiphertextLength + Proof.length
    else { return nil }
    let ciphertext = Bytes(reply.body.prefix(Primitives.kemCiphertextLength))
    let transcript = hashOfHandshake(
      context.purpose, initiator: context.identity.deviceID, responder: context.peer,
      hello: hello, ciphertext: ciphertext)
    let proof = Bytes(reply.body.dropFirst(Primitives.kemCiphertextLength))
    guard Proof.isValid(proof, role: .responder, from: context.peer, transcript: transcript),
      let secret = Primitives.decapsulate(ciphertext, secretKey: secretKey)
    else { return nil }
    let established = establish(
      .initiator, context, sessionID: sessionID, transcript: transcript, secret: secret)
    self.established = established
    return try established.session.seal(
      .finish, Proof.make(.initiator, by: context.identity, transcript: transcript))
  }

  /// Checks the peer worked out the same keys. The session may be used only after this.
  func complete(_ welcome: Envelope) -> Established? {
    guard let established, established.session.open(welcome)?.isEmpty == true else { return nil }
    return established
  }
}

/// The side that answers a handshake.
struct Responder {
  let context: HandshakeContext
  let reply: Envelope
  private let transcript: Bytes
  private let established: Established

  /// Returns nil if the hello isn't a valid one for this purpose. Only the test vectors bring their
  /// own one-time value.
  init?(
    _ context: HandshakeContext, hello: Envelope, encapsulationSeed: Bytes = Primitives.random(64)
  ) {
    guard Purpose(hello: hello) == context.purpose,
      let (ciphertext, secret) = Primitives.encapsulate(
        to: Bytes(hello.body.dropFirst()), seed: encapsulationSeed)
    else { return nil }
    self.context = context
    transcript = hashOfHandshake(
      context.purpose, initiator: context.peer, responder: context.identity.deviceID,
      hello: hello, ciphertext: ciphertext)
    established = establish(
      .responder, context, sessionID: hello.sessionID, transcript: transcript, secret: secret)
    let proof = Proof.make(.responder, by: context.identity, transcript: transcript)
    reply = Envelope(.reply, sessionID: hello.sessionID, body: ciphertext + proof)
  }

  /// Checks the peer's identity and keys. Returns the session and the welcome to send back.
  func complete(_ finish: Envelope) throws -> (established: Established, welcome: Envelope)? {
    guard let proof = established.session.open(finish),
      Proof.isValid(proof, role: .initiator, from: context.peer, transcript: transcript)
    else { return nil }
    return (established, try established.session.seal(.welcome, []))
  }
}

private enum Role: String {
  case initiator, responder
}

/// A device's public key, and its signature over everything both sides said.
private enum Proof {
  static let length = Primitives.publicKeyLength + Primitives.signatureLength

  static func make(_ role: Role, by identity: Identity, transcript: Bytes) -> Bytes {
    identity.publicKey + identity.sign(signed(role, transcript))
  }

  static func isValid(_ proof: Bytes, role: Role, from peer: DeviceID, transcript: Bytes) -> Bool {
    guard proof.count == length else { return false }
    let publicKey = Bytes(proof.prefix(Primitives.publicKeyLength))
    let signature = Bytes(proof.dropFirst(Primitives.publicKeyLength))
    return DeviceID(publicKey: publicKey) == peer
      && Primitives.isSignature(signature, of: signed(role, transcript), by: publicKey)
  }

  private static func signed(_ role: Role, _ transcript: Bytes) -> Bytes {
    Bytes("tippi v1 \(role.rawValue)\0".utf8) + transcript
  }
}

/// Hashes everything both sides said, so changing any of it makes the handshake fail. Every part has
/// a fixed length, so no two transcripts can read the same.
private func hashOfHandshake(
  _ purpose: Purpose, initiator: DeviceID, responder: DeviceID, hello: Envelope, ciphertext: Bytes
) -> Bytes {
  var said = Bytes("tippi v1 handshake\0".utf8) + [purpose.rawValue]
  for part in [initiator.bytes, responder.bytes, hello.sessionID, hello.body, ciphertext] {
    said += part
  }
  return Primitives.sha256(said)
}

/// Derives the keys from the new secret and the one the devices already share. Signatures here aren't
/// quantum-safe on their own; mixing in the shared secret means forging one isn't enough.
private func establish(
  _ role: Role, _ context: HandshakeContext, sessionID: Bytes, transcript: Bytes, secret: Bytes
) -> Established {
  let derive = { (label: String) in
    Primitives.derive("tippi v1 \(label)", from: secret + context.sharedSecret, salt: transcript)
  }
  let toResponder = derive("initiator to responder")
  let toInitiator = derive("responder to initiator")
  let session = Session(
    id: sessionID,
    sending: role == .initiator ? toResponder : toInitiator,
    receiving: role == .initiator ? toInitiator : toResponder,
    now: .now)
  return Established(session: session, pairSecret: derive("pair secret").bytes)
}

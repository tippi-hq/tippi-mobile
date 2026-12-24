import CryptoKit

/// An encrypted conversation with one other device, with one key for each direction.
///
/// It is a class so that there is only ever one of it: a copy would use the same nonces again.
final class Session {
  static let maxRecords: UInt64 = 1 << 20
  static let maxAge = Duration.seconds(60 * 60)
  private static let counterLength = 8
  private static let tagLength = 16
  /// The most plaintext one record can hold.
  static let maxPlaintext = Envelope.maxLength - Envelope.headerLength - counterLength - tagLength

  let id: Bytes
  private let sending: SymmetricKey
  private let receiving: SymmetricKey
  private let startedAt: ContinuousClock.Instant
  private var sent: UInt64 = 0
  private var lastReceived: UInt64?

  init(id: Bytes, sending: SymmetricKey, receiving: SymmetricKey, now: ContinuousClock.Instant) {
    self.id = id
    self.sending = sending
    self.receiving = receiving
    startedAt = now
  }

  /// Whether the devices should agree new keys before sending more.
  func isWornOut(now: ContinuousClock.Instant) -> Bool {
    now - startedAt >= Self.maxAge || sent >= Self.maxRecords
  }

  /// Encrypts one message into an envelope of the given kind.
  func seal(_ kind: Envelope.Kind, _ plaintext: Bytes) throws -> Envelope {
    let counter = withUnsafeBytes(of: sent.bigEndian, Bytes.init)
    sent += 1
    let box = try AES.GCM.seal(
      plaintext, using: sending, nonce: nonce(counter),
      authenticating: Envelope.header(kind, sessionID: id))
    return Envelope(kind, sessionID: id, body: counter + Bytes(box.ciphertext) + Bytes(box.tag))
  }

  /// Returns nil if the envelope was changed, replayed, reordered or made for something else.
  func open(_ envelope: Envelope) -> Bytes? {
    let body = envelope.body
    guard body.count >= Self.counterLength + Self.tagLength else { return nil }
    let counter = Bytes(body.prefix(Self.counterLength))
    let position = counter.reduce(UInt64(0)) { $0 << 8 | UInt64($1) }
    if let lastReceived, position <= lastReceived { return nil }
    let sealed = body.dropFirst(Self.counterLength)
    guard
      let box = try? AES.GCM.SealedBox(
        nonce: nonce(counter), ciphertext: sealed.dropLast(Self.tagLength),
        tag: sealed.suffix(Self.tagLength)),
      let plaintext = try? AES.GCM.open(
        box, using: receiving, authenticating: Envelope.header(envelope.kind, sessionID: id))
    else { return nil }
    // Moved only after the check passes, so a forged counter can't block the real messages.
    lastReceived = position
    return Bytes(plaintext)
  }

  private func nonce(_ counter: Bytes) throws -> AES.GCM.Nonce {
    try AES.GCM.Nonce(data: Bytes(repeating: 0, count: 4) + counter)
  }
}

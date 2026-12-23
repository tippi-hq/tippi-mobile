/// Turns the code someone typed into a full-strength secret, with CPace from
/// draft-irtf-cfrg-cpace-21, ristretto255 and SHA-512. Nobody can test guesses against what was sent.
struct CodeExchange: Sendable {
  private static let shareLength = 32
  private static let checkLength = 32

  let sessionID: Bytes
  private let scalar: Bytes
  private let share: Bytes

  /// `typing` is this phone, and `showing` the device that shows the code. Only the test vectors bring
  /// their own one-time values.
  init?(
    _ code: TypedCode, typing: DeviceID, showing: DeviceID,
    sessionID: Bytes = Primitives.random(16), random: Bytes = Primitives.random(32)
  ) {
    let channel = Self.withLengths(
      Bytes("tippi v2 code".utf8), typing.bytes, showing.bytes, Bytes(code.name.utf8))
    // The group's order is just above 2^252, so a number of 252 bits is always in range.
    var scalar = random
    scalar[31] &= 0x0f
    guard
      let share = Self.share(
        password: Bytes(code.secret.utf8), channel: channel, sessionID: sessionID, scalar: scalar)
    else { return nil }
    self.sessionID = sessionID
    self.scalar = scalar
    self.share = share
  }

  var start: Envelope { Envelope(.codeStart, sessionID: sessionID, body: share) }

  /// Returns the shared secret for the pairing handshake, or nil if the code was wrong.
  func finish(_ answer: Envelope) -> Bytes? {
    guard answer.body.count == Self.shareLength + Self.checkLength else { return nil }
    let other = Bytes(answer.body.prefix(Self.shareLength))
    guard let point = Primitives.multiply(other, by: scalar) else { return nil }
    let key = Primitives.sha512(
      Self.withLengths(Bytes("CPaceRistretto255_ISK".utf8), sessionID, point)
        + Self.withLengths(share, [], other, []))
    // An ordinary comparison is fine: the code is used up, so its timing helps no second guess.
    guard
      Primitives.derive("tippi v2 code check", from: key).bytes
        == Bytes(answer.body.suffix(Self.checkLength))
    else { return nil }
    return Primitives.derive("tippi v2 code secret", from: key).bytes
  }

  /// What one side sends: its scalar times a point that depends on the password.
  static func share(password: Bytes, channel: Bytes, sessionID: Bytes, scalar: Bytes) -> Bytes? {
    let suite = Bytes("CPaceRistretto255".utf8)
    // Zeros fill up the hash's first block, so its timing says nothing about the password.
    let padding = max(0, 128 - 1 - withLengths(password, suite).count)
    let hash = Primitives.sha512(
      withLengths(suite, password, Bytes(repeating: 0, count: padding), channel, sessionID))
    return Primitives.point(fromHash: hash).flatMap { Primitives.multiply($0, by: scalar) }
  }

  /// Joins byte strings with each one's length in front. All of ours are shorter than 128 bytes.
  static func withLengths(_ parts: Bytes...) -> Bytes {
    parts.flatMap { [UInt8($0.count)] + $0 }
  }
}

/// What the relay carries between two devices: a version, a kind, a session ID and a body.
struct Envelope: Equatable, Sendable {
  enum Kind: UInt8, Sendable {
    case hello = 1
    case reply, finish, welcome, record, reset, codeStart, codeAnswer

    /// The protocol version that brought this kind.
    var version: UInt8 {
      switch self {
      case .hello, .reply, .finish, .welcome, .record, .reset: 1
      case .codeStart, .codeAnswer: 2
      }
    }
  }

  static let maxLength = 64 * 1024
  static let headerLength = 18

  let kind: Kind
  let sessionID: Bytes
  let body: Bytes

  init(_ kind: Kind, sessionID: Bytes, body: Bytes = []) {
    self.kind = kind
    self.sessionID = sessionID
    self.body = body
  }

  /// Returns nil if the bytes are malformed or from a version this app doesn't know.
  init?(_ bytes: Bytes) {
    guard (Self.headerLength...Self.maxLength).contains(bytes.count),
      let kind = Kind(rawValue: bytes[1]), bytes[0] == kind.version
    else { return nil }
    self.init(
      kind, sessionID: Bytes(bytes[2..<Self.headerLength]),
      body: Bytes(bytes[Self.headerLength...]))
  }

  var bytes: Bytes { Self.header(kind, sessionID: sessionID) + body }

  static func header(_ kind: Kind, sessionID: Bytes) -> Bytes {
    [kind.version, kind.rawValue] + sessionID
  }
}

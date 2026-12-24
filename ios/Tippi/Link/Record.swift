/// What is inside a record's encryption: a message, or a receipt for one.
struct Record: Equatable, Sendable {
  enum Kind: UInt8, Sendable {
    case message, receipt
  }

  static let headerLength = 17
  /// The largest message one device can send another through the relay.
  static let maxContent = Session.maxPlaintext - headerLength

  let type: Kind
  let messageID: Bytes
  let content: Bytes

  init(_ type: Kind, messageID: Bytes, content: Bytes = []) {
    self.type = type
    self.messageID = messageID
    self.content = content
  }

  /// Returns nil if it isn't a kind of record this app knows.
  init?(_ plaintext: Bytes) {
    guard plaintext.count >= Self.headerLength, let type = Kind(rawValue: plaintext[0]) else {
      return nil
    }
    self.init(
      type, messageID: Bytes(plaintext[1..<Self.headerLength]),
      content: Bytes(plaintext[Self.headerLength...]))
  }

  var bytes: Bytes { [type.rawValue] + messageID + content }
}

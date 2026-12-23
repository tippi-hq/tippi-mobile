import Foundation

/// One JSON message to or from the relay. Which fields it has depends on its type.
struct RelayFrame: Codable, Equatable, Sendable {
  var type: String
  var id: Int?
  var publicKey, signature, nonce: String?
  var invite, host, peer: String?
  var to, from, payload: String?
  var code: String?

  /// Something this phone asks of the relay.
  enum Request: Sendable {
    case join(host: DeviceID, invite: String)
    case find(invite: String)
    case confirm(DeviceID)
    case unpair(DeviceID)
    case send(to: DeviceID, Envelope)
  }

  init(type: String) { self.type = type }

  init(_ request: Request, id: Int) {
    switch request {
    case .join(let host, let invite):
      self.init(type: "join")
      self.host = host.text
      self.invite = invite
    case .find(let invite):
      self.init(type: "find")
      self.invite = invite
    case .confirm(let peer):
      self.init(type: "confirm")
      self.peer = peer.text
    case .unpair(let peer):
      self.init(type: "unpair")
      self.peer = peer.text
    case .send(let peer, let envelope):
      self.init(type: "send")
      to = peer.text
      payload = envelope.bytes.base64URL
    }
    self.id = id
  }

  /// Returns nil if the text isn't a message from a relay.
  init?(_ text: String) {
    guard let frame = try? JSONDecoder().decode(Self.self, from: Data(text.utf8)) else { return nil }
    self = frame
  }

  func encoded() throws -> String {
    String(decoding: try JSONEncoder().encode(self), as: UTF8.self)
  }
}

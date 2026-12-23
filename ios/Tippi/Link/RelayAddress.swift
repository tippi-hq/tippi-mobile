import Foundation

/// Where a relay is. Two addresses are the same relay if their hosts match.
struct RelayAddress: Codable, Equatable, Sendable {
  /// What a device signs to sign in: lower case, with the port unless it is the default.
  let host: String
  let connectURL: URL

  /// Returns nil unless it is an encrypted address. Messages are encrypted either way, but without
  /// this the network would see who is talking to whom.
  init?(_ url: URL) {
    guard let name = url.host()?.lowercased(), !name.isEmpty, !name.contains(":") else { return nil }
    let isLocal = name == "localhost" || name == "127.0.0.1"
    guard url.scheme == "wss" || (url.scheme == "ws" && isLocal) else { return nil }
    let defaultPort = url.scheme == "wss" ? 443 : 80
    host = url.port.flatMap { $0 == defaultPort ? nil : "\(name):\($0)" } ?? name
    var parts = URLComponents()
    parts.scheme = url.scheme
    parts.host = name
    parts.port = url.port
    parts.path = "/v1/connect"
    guard let connectURL = parts.url else { return nil }
    self.connectURL = connectURL
  }

  static func == (one: Self, other: Self) -> Bool { one.host == other.host }
}

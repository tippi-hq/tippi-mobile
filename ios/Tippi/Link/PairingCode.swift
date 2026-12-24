import Foundation

/// A one-time code from another device. Anyone who sees it can pair, once.
enum PairingCode: Equatable, Sendable {
  case scanned(ScannedCode)
  case typed(TypedCode)

  /// Reads what was scanned or typed. Returns nil if it isn't a code.
  init?(_ text: String) {
    if let code = ScannedCode(text) {
      self = .scanned(code)
    } else if let code = TypedCode(text) {
      self = .typed(code)
    } else {
      return nil
    }
  }
}

/// What a QR code holds.
struct ScannedCode: Equatable, Sendable {
  let relay: URL
  /// The device showing the code.
  let host: DeviceID
  let secret: Bytes

  init?(_ text: String) {
    let prefix = "tippi://pair?"
    // An app link can come from anywhere, so nothing in it is trusted before it is checked.
    guard text.hasPrefix(prefix), let link = URLComponents(string: text) else { return nil }
    let value = { (name: String) in link.queryItems?.first { $0.name == name }?.value }
    guard value("v") == "1",
      let relay = value("relay").flatMap(URL.init(string:)), relay.scheme != nil,
      relay.host()?.isEmpty == false,
      let host = value("host").flatMap(DeviceID.init),
      let secret = value("secret").flatMap(Bytes.init(base64URL:)), secret.count == 32
    else { return nil }
    self.relay = relay
    self.host = host
    self.secret = secret
  }

  /// The ID the relay knows this code by.
  var invite: String {
    Primitives.derive("tippi v1 invite id", from: secret).bytes.base64URL
  }
}

/// A code short enough to type, such as K7QM4X-10TP.
struct TypedCode: Equatable, Sendable {
  /// Digits and capital letters, without the ones that look like others: I, L, O and U.
  static let characters = "0123456789ABCDEFGHJKMNPQRSTVWXYZ"
  private static let nameLength = 6
  private static let secretLength = 4

  /// How the relay finds the device showing the code.
  let name: String
  /// What the relay must never see.
  let secret: String

  init?(_ text: String) {
    let typed = Self.clean(text)
    // Swift counts some other characters as equal to ours, such as the sign for kelvin and K.
    guard typed.count == Self.nameLength + Self.secretLength,
      typed.allSatisfy({ $0.isASCII && Self.characters.contains($0) })
    else { return nil }
    name = String(typed.prefix(Self.nameLength))
    secret = String(typed.suffix(Self.secretLength))
  }

  /// Takes out what doesn't matter and settles which character was meant.
  static func clean(_ text: String) -> String {
    let meant: [Character: Character] = ["O": "0", "I": "1", "L": "1"]
    let typed = text.filter { character in
      !character.isWhitespace
        && character.unicodeScalars.first?.properties.generalCategory != .dashPunctuation
    }
    // Only ASCII, because upper-casing other letters differs between languages: ß becomes SS.
    return String(
      typed.map { $0.isASCII ? Character($0.uppercased()) : $0 }.map { meant[$0] ?? $0 })
  }

  /// The ID the relay knows this code by. It says nothing about the secret.
  var invite: String {
    Primitives.derive("tippi v2 code name", from: Bytes(name.utf8)).bytes.base64URL
  }
}

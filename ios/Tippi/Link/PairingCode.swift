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

/// A code short enough to type, such as KQOMX-WITPB.
struct TypedCode: Equatable, Sendable {
  private static let letters = "ABCDEFGHIJKLMNOPQRSTUVWXYZ"
  private static let nameLength = 6
  private static let length = 10

  /// How the relay finds the device showing the code.
  let name: String
  /// What the relay must never see.
  let secret: String

  init?(_ text: String) {
    let typed = Self.clean(text)
    guard typed.count == Self.length, Self.isLetters(typed) else { return nil }
    name = String(typed.prefix(Self.nameLength))
    secret = String(typed.dropFirst(Self.nameLength))
  }

  /// What the field shows after a change: capital letters, and the dash once the first half is in.
  static func whileTyping(_ text: String, after before: String) -> String {
    // The letter goes with the dash, or the dash would come straight back.
    if text + "-" == before { return String(text.dropLast()) }
    let typed = clean(text)
    // A pasted link is left alone.
    guard typed.count <= length, isLetters(typed) else { return text }
    // The dash only moves for letters added at the end, because the cursor moves there.
    guard text.hasPrefix(before) else { return text.uppercased() }
    guard typed.count >= length / 2 else { return typed }
    return "\(typed.prefix(length / 2))-\(typed.dropFirst(length / 2))"
  }

  /// Swift counts some other characters as equal to ours, such as the sign for kelvin and K.
  private static func isLetters(_ text: String) -> Bool {
    text.allSatisfy { $0.isASCII && letters.contains($0) }
  }

  /// Takes out what doesn't matter and settles which letter was meant.
  private static func clean(_ text: String) -> String {
    let meant: [Character: Character] = ["0": "O", "1": "I"]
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

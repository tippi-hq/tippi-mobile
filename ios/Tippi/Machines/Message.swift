import Foundation

/// What devices say to each other inside the encrypted link, as JSON.
enum Message: Equatable {
  /// What the device calls itself. Each device says it whenever it connects.
  case name(String)

  private struct Format: Codable {
    let type: String
    var name: String?
  }

  private static let longestName = 64

  /// Returns nil for anything this app doesn't know, which a newer device may well send.
  init?(_ bytes: Bytes) {
    guard let message = try? JSONDecoder().decode(Format.self, from: Data(bytes)),
      message.type == "name", let name = message.name
    else { return nil }
    // Shown in the app, so no line breaks, and nothing that hides or reorders the text around it.
    let shown = name.unicodeScalars.filter {
      ![.control, .format, .lineSeparator, .paragraphSeparator].contains($0.properties.generalCategory)
    }
    let trimmed = String(String.UnicodeScalarView(shown)).trimmingCharacters(in: .whitespaces)
    guard !trimmed.isEmpty else { return nil }
    // Not counted in characters, because one of those can have any number of accents.
    self = .name(String(trimmed.unicodeScalars.prefix(Self.longestName)))
  }

  func encoded() throws -> Bytes {
    switch self {
    case .name(let name): Bytes(try JSONEncoder().encode(Format(type: "name", name: name)))
    }
  }
}

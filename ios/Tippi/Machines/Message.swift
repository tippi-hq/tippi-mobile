import Foundation

/// What devices say to each other inside the encrypted link, as JSON. docs/architecture.md lists them.
enum Message: Equatable {
  /// One part of the content of a request or an answer, and whether another follows.
  struct Part: Equatable {
    var content: Bytes = []
    var more = false
  }

  /// What the device calls itself. Each device says it whenever it connects.
  case name(String)
  case request(id: String, method: String, path: String, headers: [String: String], Part)
  case response(id: String, status: Int, headers: [String: String], Part)
  /// The parts count up from 1. What starts the request or answer is number 0.
  case part(id: String, number: Int, Part)
  /// Either side gives up on a request.
  case cancel(id: String)

  private struct Format: Codable {
    let type: String
    var name: String?
    var id: String?
    var method: String?
    var path: String?
    var status: Int?
    var n: Int?
    var headers: [String: String]?
    var body: String?
    var more: Bool?
  }

  private static let longestName = 64
  /// No part may unpack to more, however small it arrives.
  private static let largestPart = 1024 * 1024

  /// Returns nil for anything this app doesn't know, which a newer device may well send.
  init?(_ bytes: Bytes) {
    guard let message = try? JSONDecoder().decode(Format.self, from: Data(bytes)) else { return nil }
    if message.type == "name" {
      guard let name = message.name.flatMap(Self.shown) else { return nil }
      self = .name(name)
      return
    }
    guard let id = message.id else { return nil }
    guard let part = Self.part(message) else {
      // Leaving out a part it can't read would pass off what is left as the whole.
      self = .cancel(id: id)
      return
    }
    switch message.type {
    case "request":
      guard let method = message.method, let path = message.path else { return nil }
      self = .request(id: id, method: method, path: path, headers: message.headers ?? [:], part)
    case "response":
      guard let status = message.status else { return nil }
      self = .response(id: id, status: status, headers: message.headers ?? [:], part)
    case "part":
      guard let number = message.n else { return nil }
      self = .part(id: id, number: number, part)
    case "cancel": self = .cancel(id: id)
    default: return nil
    }
  }

  func encoded() throws -> Bytes {
    var message: Format
    var part = Part()
    switch self {
    case .name(let name): message = Format(type: "name", name: name)
    case .request(let id, let method, let path, let headers, let content):
      message = Format(type: "request", id: id, method: method, path: path, headers: headers)
      part = content
    case .response(let id, let status, let headers, let content):
      message = Format(type: "response", id: id, status: status, headers: headers)
      part = content
    case .part(let id, let number, let content):
      message = Format(type: "part", id: id, n: number)
      part = content
    case .cancel(let id): message = Format(type: "cancel", id: id)
    }
    if !part.content.isEmpty { message.body = try Deflate.pack(part.content).base64EncodedString() }
    if part.more { message.more = true }
    return Bytes(try JSONEncoder().encode(message))
  }

  private static func part(_ message: Format) -> Part? {
    guard let body = message.body else { return Part(more: message.more ?? false) }
    guard let packed = Data(base64Encoded: body),
      let content = Deflate.unpack(packed, atMost: largestPart)
    else { return nil }
    return Part(content: content, more: message.more ?? false)
  }

  /// A name fit to show, or nil if nothing is left of it.
  private static func shown(_ name: String) -> String? {
    // Shown in the app, so no line breaks, and nothing that hides or reorders the text around it.
    let shown = name.unicodeScalars.filter {
      ![.control, .format, .lineSeparator, .paragraphSeparator].contains($0.properties.generalCategory)
    }
    let trimmed = String(String.UnicodeScalarView(shown)).trimmingCharacters(in: .whitespaces)
    // Not counted in characters, because one of those can have any number of accents.
    return trimmed.isEmpty ? nil : String(trimmed.unicodeScalars.prefix(longestName))
  }
}

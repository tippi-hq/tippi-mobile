import Foundation

/// What the page asks of the app over the bridge. Anything else is refused: the page is checked, but what
/// it shows comes from agents.
enum PageMessage: Equatable {
  case request(id: String, Request)
  case cancel(id: String)
  /// A request that the app won't carry. The page has to hear that, or it waits forever.
  case refused(id: String, status: Int)
  /// Opens the app's own list of paired machines.
  case machines
  /// Something of the page is on screen. The app's own script says so, not the web UI.
  case drawn
  case notifications(id: String, AboutNotifications)
  /// Has the user pick files. `original` leaves photos and videos as they are.
  case pick(id: String, from: Source, original: Bool)
  /// Asks for what other apps have shared.
  case shared(id: String)
  /// These shares are in a chat, or the user doesn't want them.
  case taken(shares: [String])
  /// Opens or saves a file of the machine's.
  case file(id: String, AboutFile, path: String, name: String)

  /// What the page wants to know or do about notifications.
  enum AboutNotifications: String, Codable {
    case permission, request, settings
  }

  enum Source: String, Codable {
    case photos, camera, files
  }

  enum AboutFile: String, Codable {
    case open, save
  }

  private struct Format: Decodable {
    let type: String
    var id: String?
    var method: String?
    var path: String?
    var headers: [String: String]?
    var body: String?
    var ask: String?
    var from: Source?
    var original: Bool?
    var name: String?
    var shares: [String]?
  }

  private static let methods: Set = ["GET", "POST", "PUT", "PATCH", "DELETE"]
  private static let headers: Set = ["content-type", "range"]
  static let longestPath = 8192
  private static let largestContent = 1024 * 1024

  init?(_ text: String) {
    guard let message = try? JSONDecoder().decode(Format.self, from: Data(text.utf8)) else {
      return nil
    }
    switch message.type {
    case "machines": self = .machines
    case "drawn": self = .drawn
    case "notifications":
      guard let id = message.id, let ask = message.ask.flatMap(AboutNotifications.init) else { return nil }
      self = .notifications(id: id, ask)
    case "pick":
      guard let id = message.id, let from = message.from else { return nil }
      self = .pick(id: id, from: from, original: message.original ?? false)
    case "shared":
      guard let id = message.id else { return nil }
      self = .shared(id: id)
    case "taken":
      guard let shares = message.shares else { return nil }
      self = .taken(shares: shares)
    case "file":
      guard let id = message.id, let ask = message.ask.flatMap(AboutFile.init), let path = message.path,
        let name = message.name
      else { return nil }
      self = .file(id: id, ask, path: path, name: name)
    case "cancel":
      guard let id = message.id else { return nil }
      self = .cancel(id: id)
    case "request":
      guard let id = message.id, Bytes(base64URL: id)?.count == 16 else { return nil }
      guard let method = message.method, Self.methods.contains(method), let path = message.path,
        path.hasPrefix("/v1/"), path.utf8.count <= Self.longestPath,
        let content = Data(base64Encoded: message.body ?? "")
      else {
        self = .refused(id: id, status: 400)
        return
      }
      guard content.count <= Self.largestContent else {
        self = .refused(id: id, status: 413)
        return
      }
      let headers = (message.headers ?? [:]).filter { Self.headers.contains($0.key) }
      self = .request(
        id: id, Request(method: method, path: path, headers: headers, content: Bytes(content)))
    default: return nil
    }
  }
}

/// What the app says to the page: a machine's answer to one of its requests.
struct PageAnswer: Encodable {
  let type: String
  let id: String
  var status: Int?
  var headers: [String: String]?
  var body: String?
  var more: Bool?

  init(_ answer: Answer, to id: String) {
    self.id = id
    switch answer {
    case .started(let status, let headers):
      (type, self.status, self.headers, more) = ("response", status, headers, true)
    case .content(let content):
      (type, body, more) = ("part", Data(content).base64EncodedString(), true)
    case .ended: type = "part"
    case .lost: type = "cancel"
    }
  }

  init(refusing id: String, status: Int) {
    let reason = status == 413 ? "The request is too large" : "The app can’t send this request"
    (type, self.id, self.status) = ("response", id, status)
    headers = ["content-type": "application/json"]
    body = Data(#"{"error":"\#(reason)"}"#.utf8).base64EncodedString()
  }
}

/// What the app says about notifications.
struct NotificationsAnswer: Encodable {
  let type = "notifications"
  let id: String
  let ask: PageMessage.AboutNotifications
  let permission: Notices.Permission
}

/// What the user picked.
struct PickedAnswer: Encodable {
  let type = "picked"
  let id: String
  let files: [PhoneFile]
}

/// What other apps have shared.
struct SharedAnswer: Encodable {
  let type = "shared"
  let id: String
  let shares: [String]
  /// Something is still being made smaller.
  let waiting: Bool
  let files: [PhoneFile]
  let text: String
}

/// Says that there is something to ask for.
struct SharedNews: Encodable {
  let type = "shared"
}

/// What came of opening or saving a file.
struct FileAnswer: Encodable {
  enum Status: String, Encodable {
    case done, cancelled, failed
    case tooLarge = "too-large"
  }

  let type = "file"
  let id: String
  let status: Status
}

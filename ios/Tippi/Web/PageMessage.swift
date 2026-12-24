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
  case notifications(id: String, AboutNotifications)

  /// What the page wants to know or do about notifications.
  enum AboutNotifications: String, Codable {
    case permission, request, settings
  }

  private struct Format: Decodable {
    let type: String
    var id: String?
    var method: String?
    var path: String?
    var headers: [String: String]?
    var body: String?
    var ask: AboutNotifications?
  }

  private static let methods: Set = ["GET", "POST", "PUT", "PATCH", "DELETE"]
  private static let headers: Set = ["content-type", "range"]
  private static let longestPath = 8192
  private static let largestContent = 1024 * 1024

  init?(_ text: String) {
    guard let message = try? JSONDecoder().decode(Format.self, from: Data(text.utf8)) else {
      return nil
    }
    switch message.type {
    case "machines": self = .machines
    case "notifications":
      guard let id = message.id, let ask = message.ask else { return nil }
      self = .notifications(id: id, ask)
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

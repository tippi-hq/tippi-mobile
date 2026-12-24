import Foundation

/// What a machine has to tell its user, and what is over. docs/architecture.md describes both.
struct News: Decodable, Equatable {
  let notices: [Notice]
  let withdrawn: [String]
}

struct Notice: Decodable, Equatable {
  let id: String
  let urgency: String
  let chat: ChatPlace
  let title: String
  let body: String

  private enum Keys: CodingKey { case id, urgency, title, body }

  init(from decoder: any Decoder) throws {
    let values = try decoder.container(keyedBy: Keys.self)
    id = try values.decode(String.self, forKey: .id)
    urgency = try values.decode(String.self, forKey: .urgency)
    title = try values.decode(String.self, forKey: .title)
    body = try values.decode(String.self, forKey: .body)
    chat = try ChatPlace(from: decoder)
  }
}

/// A chat, and the message or question in it that a notice is about.
struct ChatPlace: Codable, Equatable {
  let sessionId: String
  let focusId: String?

  init?(sessionId: String, focusId: String? = nil) {
    // They become part of an address, so nothing else may pass for one.
    guard Self.isID(sessionId), focusId.map(Self.isID) ?? true else { return nil }
    (self.sessionId, self.focusId) = (sessionId, focusId)
  }

  init(from decoder: any Decoder) throws {
    let values = try decoder.container(keyedBy: CodingKeys.self)
    let place = Self(
      sessionId: try values.decode(String.self, forKey: .sessionId),
      focusId: try values.decodeIfPresent(String.self, forKey: .focusId))
    guard let place else { throw LinkError.refused }
    self = place
  }

  /// Where the web UI shows it.
  var path: String { "/chat/\(sessionId)" + (focusId.map { "?focus=\($0)" } ?? "") }

  private static func isID(_ text: String) -> Bool {
    text.utf8.count == 26 && text.allSatisfy { "0123456789ABCDEFGHJKMNPQRSTVWXYZ".contains($0) }
  }
}

extension Asking {
  private var newsPath: String { "/v1/notifications/phone/news" }
  /// iOS gives an extension 30 seconds in all. A machine that is asleep mustn't use them up.
  private var patience: Duration { .seconds(10) }

  /// Asks all these machines at once. One that doesn't answer is left out.
  func news(from machines: [Machine]) async -> [(machine: Machine, news: News)] {
    let asked = machines.map { machine in
      Task {
        let answer = try await download(newsPath, from: machine.id, patience: patience)
        return try JSONDecoder().decode(News.self, from: answer)
      }
    }
    var all: [(Machine, News)] = []
    for (machine, answer) in zip(machines, asked) {
      if let news = try? await answer.value { all.append((machine, news)) }
    }
    return all
  }

  /// Says that these are shown or taken back. If it doesn't arrive, the machine repeats them.
  func setTold(_ ids: [String], to machine: DeviceID) async {
    guard !ids.isEmpty, let content = try? JSONEncoder().encode(["ids": ids]) else { return }
    let request = Request(
      method: "POST", path: "\(newsPath)/told", headers: ["content-type": "application/json"],
      content: Bytes(content))
    _ = try? await fetch(request, from: machine, patience: patience)
  }
}

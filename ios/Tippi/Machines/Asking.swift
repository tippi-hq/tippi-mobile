import Foundation

/// Whatever can ask the paired machines for something: the app, and its notification extension.
@MainActor
protocol Asking: AnyObject {
  /// Returns an ID to cancel it with.
  func ask(_ request: Request, of machine: DeviceID, onAnswer: @escaping Requests.OnAnswer) -> String
  func cancel(_ id: String)
}

private let largestAnswer = 10 * 1024 * 1024

/// An answer that has come in full, and is a success.
struct WholeAnswer {
  var headers: [String: String] = [:]
  var content = Data()
}

extension Asking {
  func download(
    _ path: String, from machine: DeviceID, patience: Duration = .seconds(45)
  ) async throws -> Data {
    try await fetch(Request(path: path), from: machine, patience: patience)
  }

  /// The content of an answer, as `answer` reads it.
  @discardableResult
  func fetch(
    _ request: Request, from machine: DeviceID, patience: Duration = .seconds(45),
    limit: Duration? = nil, largest: Int = largestAnswer
  ) async throws -> Data {
    try await answer(to: request, from: machine, patience: patience, limit: limit, largest: largest).content
  }

  /// Reads one whole answer. Gives up when nothing of it comes for a while, or if it isn't a success. With a
  /// `limit`, all of it has to be there by then.
  func answer(
    to request: Request, from machine: DeviceID, patience: Duration = .seconds(45),
    limit: Duration? = nil, largest: Int = largestAnswer
  ) async throws -> WholeAnswer {
    var id: String?
    do {
      return try await result { completion in
        let answer = Pending(completion)
        var whole = WholeAnswer()
        answer.expire(after: limit ?? patience)
        let renew = { if limit == nil { answer.expire(after: patience) } }
        id = ask(request, of: machine) {
          switch $0 {
          case .started(200..<300, let headers):
            whole.headers = headers
            renew()
          case .started: answer.end(.failure(.refused))
          case .content(let more):
            whole.content += more
            if whole.content.count > largest { answer.end(.failure(.refused)) } else { renew() }
          case .ended: answer.end(.success(whole))
          case .lost: answer.end(.failure(.closed))
          }
        }
      }
    } catch {
      // Nobody waits for the rest.
      if let id { cancel(id) }
      throw error
    }
  }
}

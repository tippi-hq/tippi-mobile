import Foundation

/// Whatever can ask the paired machines for something: the app, and its notification extension.
@MainActor
protocol Asking: AnyObject {
  /// Returns an ID to cancel it with.
  func ask(_ request: Request, of machine: DeviceID, onAnswer: @escaping Requests.OnAnswer) -> String
  func cancel(_ id: String)
}

private let largestAnswer = 10 * 1024 * 1024

extension Asking {
  func download(
    _ path: String, from machine: DeviceID, patience: Duration = .seconds(45)
  ) async throws -> Data {
    try await fetch(Request(path: path), from: machine, patience: patience)
  }

  /// Reads one whole answer. Gives up when nothing of it comes for a while, or if it isn't a success.
  @discardableResult
  func fetch(
    _ request: Request, from machine: DeviceID, patience: Duration = .seconds(45)
  ) async throws -> Data {
    var id: String?
    do {
      let content: Bytes = try await result { completion in
        let answer = Pending(completion)
        var content: Bytes = []
        answer.expire(after: patience)
        id = ask(request, of: machine) {
          switch $0 {
          case .started(200..<300, _): answer.expire(after: patience)
          case .started: answer.end(.failure(.refused))
          case .content(let more):
            content += more
            if content.count > largestAnswer {
              answer.end(.failure(.refused))
            } else {
              answer.expire(after: patience)
            }
          case .ended: answer.end(.success(content))
          case .lost: answer.end(.failure(.closed))
          }
        }
      }
      return Data(content)
    } catch {
      // Nobody waits for the rest.
      if let id { cancel(id) }
      throw error
    }
  }
}

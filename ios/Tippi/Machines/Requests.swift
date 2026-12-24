import Foundation

/// An HTTP request in all but its wrapping.
struct Request: Equatable {
  var method = "GET"
  var path: String
  var headers: [String: String] = [:]
  var content: Bytes = []
}

/// What a machine answers, bit by bit. It ends with `ended` or `lost`.
enum Answer: Equatable {
  case started(status: Int, headers: [String: String])
  case content(Bytes)
  case ended
  /// The connection went, or the machine gave up. What came before may be cut short.
  case lost
}

/// What this phone has asked its machines for, and hasn't been answered in full.
@MainActor
final class Requests {
  typealias OnAnswer = @MainActor (Answer) -> Void

  private struct Open {
    let machine: DeviceID
    let onAnswer: OnAnswer
    /// How many parts of the answer have come.
    var parts = 0
    /// Runs out when an answer that has started stays silent.
    var silence: Task<Void, Never>?
  }

  /// As base64, and even if it doesn't shrink, this leaves room for the headers in a 64 KB message.
  private static let partLength = 42_000
  /// A machine says something every 30 seconds, even if there is no news.
  private let silenceLimit: Duration
  private var open: [String: Open] = [:]

  init(silenceLimit: Duration = .seconds(45)) { self.silenceLimit = silenceLimit }

  /// Asks a machine for something. Returns the request's ID, to cancel it with.
  func ask(
    _ request: Request, of machine: DeviceID,
    over connect: @escaping @MainActor () async throws -> DeviceLink,
    onAnswer: @escaping OnAnswer
  ) -> String {
    let id = Primitives.random(16).base64URL
    open[id] = Open(machine: machine, onAnswer: onAnswer)
    Task {
      do {
        let link = try await connect()
        for message in Self.messages(request, id: id) {
          // Cancelled in the meantime.
          guard open[id] != nil else { return }
          try await link.send(message.encoded(), to: machine)
        }
      } catch LinkError.offline, LinkError.sessionLost {
        // The machine is gone or has restarted, so the rest won't be answered either.
        lose(machine)
      } catch {
        end(id, .lost)
      }
    }
    return id
  }

  /// Returns the machine that may still be working on it.
  func cancel(_ id: String) -> DeviceID? {
    let machine = open[id]?.machine
    close(id)
    return machine
  }

  /// Takes an answer. Returns false if nobody waits for it, or not any more, so the machine can stop.
  func receive(_ message: Message, from machine: DeviceID) -> Bool {
    switch message {
    case .response(let id, let status, let headers, let part):
      // Only the machine that was asked may answer, and only once.
      guard let request = open[id], request.machine == machine, request.parts == 0 else {
        return false
      }
      request.onAnswer(.started(status: status, headers: headers))
      take(part, of: id)
    case .part(let id, let number, let part):
      guard let request = open[id], request.machine == machine else { return false }
      // The relay can drop messages, and an answer with a hole must not pass for a whole one.
      guard request.parts > 0, number == request.parts else {
        end(id, .lost)
        return false
      }
      take(part, of: id)
    case .cancel(let id):
      if open[id]?.machine == machine { end(id, .lost) }
    case .name, .request: break
    }
    return true
  }

  /// Gives up on everything asked of one machine, or of all.
  func lose(_ machine: DeviceID? = nil) {
    for (id, request) in open where machine == nil || request.machine == machine { end(id, .lost) }
  }

  private func take(_ part: Message.Part, of id: String) {
    open[id]?.parts += 1
    if !part.content.isEmpty { open[id]?.onAnswer(.content(part.content)) }
    // It may have been cancelled because of that content.
    guard let machine = open[id]?.machine else { return }
    guard part.more else { return end(id, .ended) }
    open[id]?.silence?.cancel()
    open[id]?.silence = Task { [silenceLimit] in
      try? await Task.sleep(for: silenceLimit)
      // The machine is gone, so nothing else it was asked for will come either.
      if !Task.isCancelled { lose(machine) }
    }
  }

  private func end(_ id: String, _ answer: Answer) {
    guard let request = open[id] else { return }
    close(id)
    request.onAnswer(answer)
  }

  private func close(_ id: String) { open.removeValue(forKey: id)?.silence?.cancel() }

  private static func messages(_ request: Request, id: String) -> [Message] {
    let starts = stride(from: 0, to: max(request.content.count, 1), by: partLength)
    return starts.enumerated().map { number, start in
      let end = min(start + partLength, request.content.count)
      let part = Message.Part(
        content: Bytes(request.content[start..<end]), more: end < request.content.count)
      guard number == 0 else { return .part(id: id, number: number, part) }
      return .request(
        id: id, method: request.method, path: request.path, headers: request.headers, part)
    }
  }
}

extension Phone {
  private static let largestDownload = 10 * 1024 * 1024

  /// Reads one whole answer. Gives up when nothing of it comes for a while.
  func download(
    _ path: String, from machine: DeviceID, patience: Duration = .seconds(45)
  ) async throws -> Data {
    var id: String?
    do {
      let content: Bytes = try await result { completion in
        let download = Pending(completion)
        var content: Bytes = []
        download.expire(after: patience)
        id = ask(Request(path: path), of: machine) { answer in
          switch answer {
          case .started(200, _): download.expire(after: patience)
          case .started: download.end(.failure(.refused))
          case .content(let more):
            content += more
            if content.count > Self.largestDownload {
              download.end(.failure(.refused))
            } else {
              download.expire(after: patience)
            }
          case .ended: download.end(.success(content))
          case .lost: download.end(.failure(.closed))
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

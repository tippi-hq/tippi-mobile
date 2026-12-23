/// Something this phone waits for, which ends once: with an answer, an error or a timeout.
@MainActor
final class Pending<Value: Sendable> {
  typealias Completion = @MainActor (Result<Value, LinkError>) -> Void

  private var completion: Completion?
  private var timer: Task<Void, Never>?

  init(_ completion: @escaping Completion) {
    self.completion = completion
  }

  func expire(after limit: Duration) {
    timer?.cancel()
    timer = Task { [weak self] in
      try? await Task.sleep(for: limit)
      if !Task.isCancelled { self?.end(.failure(.timeout)) }
    }
  }

  func end(_ result: Result<Value, LinkError>) {
    timer?.cancel()
    // Cleared first, because the completion may lead back here.
    let completion = completion
    self.completion = nil
    completion?(result)
  }
}

/// Waits for work that reports back through a completion.
@MainActor
func result<Value: Sendable>(
  of start: @MainActor (@escaping Pending<Value>.Completion) -> Void
) async throws -> Value {
  try await withCheckedThrowingContinuation { continuation in
    start { continuation.resume(with: $0.mapError { $0 as any Error }) }
  }
}

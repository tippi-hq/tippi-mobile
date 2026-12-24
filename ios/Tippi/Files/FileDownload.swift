import Foundation

enum DownloadError: Error { case tooLarge }

private let piece = 5 * 1024 * 1024
private let tries = 3

extension Asking {
  /// Fetches a file in pieces, so that a lost connection costs no more than one of them.
  func downloadFile(
    _ path: String, from machine: DeviceID, to url: URL, largest: Int = PickedFiles.largest,
    pause: Duration = .seconds(1)
  ) async throws {
    guard FileManager.default.createFile(atPath: url.path, contents: nil) else {
      throw CocoaError(.fileWriteUnknown)
    }
    let file = try FileHandle(forWritingTo: url)
    defer { try? file.close() }
    var size: Int?
    var written = 0
    repeat {
      let range = "bytes=\(written)-\(written + piece - 1)"
      let answer = try await patiently(Request(path: path, headers: ["range": range]), machine, pause)
      try Task.checkCancellation()
      // Nil from an engine that sent all of it at once.
      let part = try answer.headers["content-range"].map { header in
        guard let range = ContentRange(header) else { throw LinkError.refused }
        return range
      }
      let whole = part?.size ?? answer.content.count
      guard whole <= largest else { throw DownloadError.tooLarge }
      // Otherwise the file has changed, or this is not what was asked for.
      guard (part?.start ?? 0) == written, size ?? whole == whole,
        part == nil || !answer.content.isEmpty
      else { throw LinkError.refused }
      try file.write(contentsOf: answer.content)
      written += answer.content.count
      size = whole
      guard written <= whole else { throw LinkError.refused }
    } while written < size ?? 0
  }

  private func patiently(
    _ request: Request, _ machine: DeviceID, _ pause: Duration
  ) async throws -> WholeAnswer {
    for _ in 1..<tries {
      do {
        return try await answer(to: request, from: machine)
      } catch LinkError.closed, LinkError.timeout {
        try await Task.sleep(for: pause)
      }
    }
    return try await answer(to: request, from: machine)
  }
}

/// `bytes 0-99/1234`
private struct ContentRange {
  let start: Int
  let size: Int

  init?(_ header: String) {
    guard let match = header.wholeMatch(of: /bytes (\d+)-\d+\/(\d+)/), let start = Int(match.1),
      let size = Int(match.2)
    else { return nil }
    self.start = start
    self.size = size
  }
}

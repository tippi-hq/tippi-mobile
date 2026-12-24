import CryptoKit
import Foundation

/// The files of a machine's web UI, as the machine lists them.
struct WebUI: Codable, Equatable, Sendable {
  struct File: Codable, Equatable, Sendable {
    let path: String
    let type: String
    let size: Int
    let sha256: String
  }

  /// The content security policy that the page runs under.
  let policy: String
  let files: [File]

  private static let largestFile = 10 * 1024 * 1024
  private static let largestTotal = 100 * 1024 * 1024
  private static let mostFiles = 5000

  /// Whether this app can keep it. A machine may have been broken into, so its word isn't enough.
  var isAcceptable: Bool {
    files.count <= Self.mostFiles
      && files.allSatisfy { file in
        (0...Self.largestFile).contains(file.size) && file.path.hasPrefix("/")
          && file.sha256.count == 64 && file.sha256.allSatisfy { "0123456789abcdef".contains($0) }
      }
      && files.reduce(0) { $0 + $1.size } <= Self.largestTotal
      && files.contains { $0.path == Self.page }
  }

  private static let page = "/index.html"

  /// The page shows its own screens for paths that aren't files.
  func file(at path: String) -> File? {
    if let file = files.first(where: { $0.path == path }) { return file }
    let name = path.split(separator: "/").last ?? ""
    return name.contains(".") ? nil : files.first { $0.path == Self.page }
  }
}

/// This phone's copy of one machine's web UI. Each file is checked whenever it is read, and one that is
/// missing is fetched from the machine.
actor SavedUI {
  typealias Fetch = @Sendable (_ path: String) async throws -> Data

  static let listPath = "/v1/web-ui"
  /// The machine takes 32 requests at once, and the page needs some for itself.
  private static let fetchesAtOnce = 8
  private static let updatesAtOnce = 4

  private let folder: URL
  private let fetch: Fetch
  /// The version the page runs. It stays the same until the page is opened again.
  private var current: WebUI?
  /// Files on their way, so that the page and an update don't both fetch one.
  private var fetching: [String: Task<Data, any Error>] = [:]
  private var free = SavedUI.fetchesAtOnce
  private var queue: [CheckedContinuation<Void, Never>] = []

  init(in folder: URL, fetch: @escaping Fetch) {
    self.folder = folder
    self.fetch = fetch
  }

  /// Picks the version to open: the saved one, or the machine's if nothing is saved yet.
  func open() async throws -> WebUI {
    let version = if let saved { saved } else { try await latest() }
    current = version
    return version
  }

  func content(of file: WebUI.File) async throws -> Data {
    if let content = saved(file) { return content }
    if let underway = fetching[file.sha256] { return try await underway.value }
    let task = Task { try await fetchInTurn(file) }
    fetching[file.sha256] = task
    defer { fetching[file.sha256] = nil }
    return try await task.value
  }

  private func fetchInTurn(_ file: WebUI.File) async throws -> Data {
    await takeTurn()
    defer { endTurn() }
    let content: Data
    do {
      content = try await fetch(file.path)
    } catch LinkError.closed {
      // The relay may have dropped a part of it, and the page doesn't ask for a file twice.
      content = try await fetch(file.path)
    }
    guard Self.isIntact(content, file) else { throw LinkError.refused }
    try FileManager.default.createDirectory(at: files, withIntermediateDirectories: true)
    try content.write(to: files.appending(path: file.sha256), options: .atomic)
    return content
  }

  private func takeTurn() async {
    if free > 0 { free -= 1 } else { await withCheckedContinuation { queue.append($0) } }
  }

  private func endTurn() {
    if queue.isEmpty { free += 1 } else { queue.removeFirst().resume() }
  }

  /// Fetches what is new on the machine. The page gets it the next time it opens.
  func update() async throws {
    let version = try await latest()
    guard version != saved else { return }
    // Before too, so that updates which never finish can't fill the phone.
    deleteUnused(besides: version)
    var missing = version.files.filter { saved($0) == nil }[...]
    try await withThrowingTaskGroup(of: Void.self) { group in
      // Not all of them, so that what the page asks for meanwhile gets its turn soon.
      for file in missing.prefix(Self.updatesAtOnce) {
        group.addTask { _ = try await self.content(of: file) }
      }
      missing = missing.dropFirst(Self.updatesAtOnce)
      while try await group.next() != nil {
        if let file = missing.popFirst() {
          group.addTask { _ = try await self.content(of: file) }
        }
      }
    }
    // Written last, so that a list on disk always means that all of its files are too.
    try JSONEncoder().encode(version).write(to: list, options: .atomic)
    deleteUnused(besides: version)
  }

  private var files: URL { folder.appending(path: "files") }
  private var list: URL { folder.appending(path: "list.json") }

  private var saved: WebUI? {
    guard let data = try? Data(contentsOf: list),
      let version = try? JSONDecoder().decode(WebUI.self, from: data), version.isAcceptable
    else { return nil }
    return version
  }

  private func latest() async throws -> WebUI {
    let answer = try await fetch(Self.listPath)
    guard let version = try? JSONDecoder().decode(WebUI.self, from: answer), version.isAcceptable
    else { throw LinkError.refused }
    return version
  }

  private func saved(_ file: WebUI.File) -> Data? {
    guard let content = try? Data(contentsOf: files.appending(path: file.sha256)),
      Self.isIntact(content, file)
    else { return nil }
    return content
  }

  private func deleteUnused(besides version: WebUI) {
    let used = Set([version, saved, current].compactMap { $0?.files }.joined().map(\.sha256))
    let names = (try? FileManager.default.contentsOfDirectory(atPath: files.path)) ?? []
    for name in names where !used.contains(name) {
      // One that stays only takes up space, and the next update tries again.
      try? FileManager.default.removeItem(at: files.appending(path: name))
    }
  }

  private static func isIntact(_ content: Data, _ file: WebUI.File) -> Bool {
    content.count == file.size
      && SHA256.hash(data: content).map { String(format: "%02x", $0) }.joined() == file.sha256
  }
}

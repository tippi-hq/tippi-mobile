import CryptoKit
import Foundation
import Testing

@testable import Tippi

@Suite(.timeLimit(.minutes(1))) struct SavedUITests {
  /// A machine's files, which a test can change.
  private actor Server {
    var files: [String: Data] = [:]
    var policy = "default-src 'self'"
    var isReachable = true
    /// Files whose first answer is lost on the way.
    var loses: Set<String> = []
    private(set) var busiest = 0
    private var busy = 0
    /// Changes the list after it is made.
    var tamper: @Sendable (inout [WebUI.File]) -> Void = { _ in }
    private(set) var fetched: [String] = []

    init(_ files: [String: String]) { self.files = files.mapValues { Data($0.utf8) } }

    func set(_ path: String, _ content: String?) { files[path] = content.map { Data($0.utf8) } }
    func set(reachable: Bool) { isReachable = reachable }
    func set(tamper: @escaping @Sendable (inout [WebUI.File]) -> Void) { self.tamper = tamper }

    func set(loses: Set<String>) { self.loses = loses }

    func fetch(_ path: String) async throws -> Data {
      guard isReachable else { throw LinkError.closed }
      fetched.append(path)
      busy += 1
      busiest = max(busiest, busy)
      try await Task.sleep(for: .milliseconds(5))
      busy -= 1
      if loses.remove(path) != nil { throw LinkError.closed }
      if path == SavedUI.listPath {
        var list = files.map { path, content in
          WebUI.File(
            path: path, type: "text/plain", size: content.count,
            sha256: SHA256.hash(data: content).map { String(format: "%02x", $0) }.joined())
        }
        tamper(&list)
        return try JSONEncoder().encode(WebUI(policy: policy, files: list))
      }
      guard let content = files[path] else { throw LinkError.refused }
      return content
    }
  }

  private let folder = URL.temporaryDirectory.appending(path: UUID().uuidString)
  private let server = Server(["/index.html": "page", "/a.js": "code"])
  private func saved() -> SavedUI { SavedUI(in: folder) { [server] in try await server.fetch($0) } }

  private func read(_ path: String, of version: WebUI, from saved: SavedUI) async throws -> String {
    let file = try #require(version.file(at: path))
    return String(decoding: try await saved.content(of: file), as: UTF8.self)
  }

  private func names() throws -> [String] {
    try FileManager.default.contentsOfDirectory(atPath: folder.appending(path: "files").path)
  }

  private func spoil() throws {
    for name in try names() {
      try Data("evil".utf8).write(to: folder.appending(path: "files/\(name)"))
    }
  }

  @Test func theCopyWorksWithoutTheMachine() async throws {
    let first = saved()
    #expect(try await read("/", of: first.open(), from: first) == "page")
    try await first.update()
    await server.set(reachable: false)
    let second = saved()
    #expect(try await read("/a.js", of: second.open(), from: second) == "code")
  }

  /// The machine refuses more than 32 requests at once, and the page would then not open.
  @Test func aPageThatNeedsManyFilesGetsThemInTurn() async throws {
    for number in 1...60 { await server.set("/\(number).js", "code \(number)") }
    await server.set(loses: ["/7.js"])
    let saved = saved()
    let version = try await saved.open()
    try await withThrowingTaskGroup(of: Void.self) { group in
      // The page and an update want the same ones.
      group.addTask { try await saved.update() }
      for file in version.files { group.addTask { _ = try await saved.content(of: file) } }
      try await group.waitForAll()
    }
    #expect(await server.busiest <= 9)
    let files = await server.fetched.filter { $0 != SavedUI.listPath }
    #expect(files.count == 63)
    #expect(Set(files).count == 62)
  }

  @Test func theFirstTimeNeedsTheMachine() async {
    await server.set(reachable: false)
    await #expect(throws: LinkError.closed) { try await saved().open() }
  }

  @Test func aNewVersionWaitsUntilThePageOpensAgain() async throws {
    try await saved().update()
    let saved = saved()
    let old = try await saved.open()
    await server.set("/index.html", "new page")
    await server.set("/a.js", nil)
    await server.set("/b.js", "new code")
    try await saved.update()
    #expect(try await read("/a.js", of: old, from: saved) == "code")
    let new = try await saved.open()
    #expect(try await read("/", of: new, from: saved) == "new page")
    #expect(new.file(at: "/a.js") == nil)
    // The old files are deleted once nothing uses them.
    #expect(try names().count == 4)
    await server.set("/b.js", "newer code")
    try await saved.update()
    #expect(try names().count == 3)
  }

  @Test func anUpdateThatStopsHalfwayChangesNothing() async throws {
    try await saved().update()
    await server.set("/index.html", "new page")
    await server.set(tamper: { $0.append(.init(path: "/lost.js", type: "", size: 1, sha256: String(repeating: "0", count: 64))) })
    await #expect(throws: LinkError.refused) { try await saved().update() }
    let after = saved()
    #expect(try await read("/", of: after.open(), from: after) == "page")
  }

  @Test func updatesThatNeverFinishDoNotFillThePhone() async throws {
    try await saved().update()
    await server.set(tamper: { $0.append(.init(path: "/lost.js", type: "", size: 1, sha256: String(repeating: "0", count: 64))) })
    for number in 1...5 {
      await server.set("/a.js", "code \(number)")
      await #expect(throws: LinkError.refused) { try await saved().update() }
    }
    // The saved version, and what is new in the last one.
    #expect(try names().count <= 3)
  }

  @Test func aFileThatIsNotWhatTheListSaysIsRefused() async throws {
    let saved = saved()
    let version = try await saved.open()
    await server.set("/a.js", "evil")
    await #expect(throws: LinkError.refused) { try await read("/a.js", of: version, from: saved) }
    #expect((try? names()) ?? [] == [])
  }

  @Test func aChangedCopyIsNotUsed() async throws {
    let saved = saved()
    try await saved.update()
    try spoil()
    #expect(try await read("/a.js", of: saved.open(), from: saved) == "code")
    await server.set(reachable: false)
    try spoil()
    let version = try await saved.open()
    var failures = 0
    for file in version.files where (try? await saved.content(of: file)) == nil { failures += 1 }
    #expect(failures == 2)
  }

  private static let hash = String(repeating: "a", count: 64)
  private static let page = WebUI.File(path: "/index.html", type: "", size: 1, sha256: hash)

  private static func file(_ path: String = "/a", size: Int = 1, sha256: String = hash) -> WebUI.File {
    .init(path: path, type: "", size: size, sha256: sha256)
  }

  private static let wrongLists: [[WebUI.File]] = [
    [],
    [page, file("a")],
    [page, file(size: -1)],
    [page, file(size: 11 * 1024 * 1024)],
    // The hash names the file on disk.
    [page, file(sha256: "../../" + String(repeating: "a", count: 58))],
    [page, file(sha256: "a")],
    Array(repeating: page, count: 5001),
    [page] + Array(repeating: file(size: 10 * 1024 * 1024), count: 11),
  ]

  @Test(arguments: wrongLists)
  func aListThatCannotBeRightIsRefused(files: [WebUI.File]) async {
    await server.set(tamper: { $0 = files })
    await #expect(throws: LinkError.refused) { try await saved().open() }
  }

  @Test func onlyThePagesOwnPathsShowThePage() {
    let version = WebUI(policy: "", files: [Self.page, .init(path: "/a.js", type: "", size: 1, sha256: Self.hash)])
    #expect(version.isAcceptable)
    #expect(version.file(at: "/chat/1") == Self.page)
    #expect(version.file(at: "/a.js")?.path == "/a.js")
    #expect(version.file(at: "/b.js") == nil)
  }
}

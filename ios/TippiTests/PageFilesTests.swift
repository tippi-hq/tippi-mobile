import Foundation
import Testing
import UniformTypeIdentifiers

@testable import Tippi

/// A user who picks these, and looks at what is opened.
@MainActor
final class FakeScreen: FileScreen {
  var picks: [(name: String, content: Bytes)] = []
  var unreadable: [String] = []
  var saves = true
  /// The names and contents of what was opened or saved.
  private(set) var seen: [String: Data] = [:]
  private(set) var last: URL?
  private(set) var said: [String] = []

  func pick(from source: PageMessage.Source, to folder: URL) async -> (files: [LocalFile], unreadable: [String]) {
    let files = picks.compactMap { name, content -> LocalFile? in
      guard let url = try? LocalFile.place(for: name, in: folder), (try? Data(content).write(to: url)) != nil
      else { return nil }
      let type = UTType(filenameExtension: url.pathExtension) ?? .data
      return LocalFile(url: url, name: name, type: type)
    }
    return (files, unreadable)
  }

  func open(_ file: URL) async -> Bool { see(file) }
  func save(_ file: URL) async -> Bool { see(file) && saves }
  func say(unreadable names: [String]) { said += names }

  private func see(_ file: URL) -> Bool {
    last = file
    seen[file.lastPathComponent] = try? Data(contentsOf: file)
    return true
  }
}

/// A machine with one file.
@MainActor
private final class FakeEngine: Asking {
  var content = Data()
  /// How many answers get lost before one arrives.
  var losses = 0
  var knowsRanges = true
  /// Called before each answer.
  var onAsk: () -> Void = {}
  /// What it claims, whatever the file is.
  var claimedRange: String?
  private(set) var ranges: [String?] = []

  func ask(_ request: Request, of machine: DeviceID, onAnswer: @escaping Requests.OnAnswer) -> String {
    let range = request.headers["range"]
    ranges.append(range)
    onAsk()
    Task {
      guard losses == 0 else {
        losses -= 1
        return onAnswer(.lost)
      }
      var part = content
      var headers: [String: String] = [:]
      if knowsRanges, let match = range?.wholeMatch(of: /bytes=(\d+)-(\d+)/), let start = Int(match.1),
        let end = Int(match.2), start < content.count
      {
        let last = min(end, content.count - 1)
        part = content[start...last]
        headers["content-range"] = claimedRange ?? "bytes \(start)-\(last)/\(content.count)"
      }
      onAnswer(.started(status: headers.isEmpty ? 200 : 206, headers: headers))
      onAnswer(.content(Bytes(part)))
      onAnswer(.ended)
    }
    return "id"
  }

  func cancel(_ id: String) {}
}

@MainActor
@Suite(.timeLimit(.minutes(1))) struct PageFilesTests {
  private let folder = URL.temporaryDirectory.appending(path: UUID().uuidString)
  private let engine = FakeEngine()
  private let screen = FakeScreen()
  private let picked: PickedFiles
  private let files: PageFiles

  init() {
    picked = PickedFiles(in: folder)
    let inbox = SharedInbox(nil, files: picked)
    files = PageFiles(of: FakeRelay.stranger, on: engine, screen: screen, files: picked, inbox: inbox)
  }

  private var left: [String] { (try? FileManager.default.contentsOfDirectory(atPath: folder.path)) ?? [] }

  @Test func aFileIsOpenedAndThenGone() async throws {
    engine.content = Data("answer".utf8)
    #expect(await files.hand("/v1/projects/x/content?path=a.txt", named: "a.txt", to: .open) == .done)
    #expect(screen.seen == ["a.txt": engine.content])
    #expect(left.isEmpty)
    #expect(await files.hand("/v1/projects/x", named: "a.txt", to: .save) == .done)
    screen.saves = false
    #expect(await files.hand("/v1/projects/x", named: "a.txt", to: .save) == .cancelled)
    #expect(left.isEmpty)
  }

  @Test(arguments: [0, 1, 5 * 1024 * 1024, 11 * 1024 * 1024])
  func aFileComesInPieces(size: Int) async throws {
    engine.content = Data((0..<size).map { UInt8(truncatingIfNeeded: $0 / 1000) })
    #expect(await files.hand("/v1/projects/x", named: "a", to: .open) == .done)
    #expect(screen.seen["a"] == engine.content)
    #expect(engine.ranges.count == max(1, (size + 5 * 1024 * 1024 - 1) / (5 * 1024 * 1024)))
  }

  @Test func anEngineThatKnowsNoPartsSendsItAll() async throws {
    engine.content = Data(count: 6 * 1024 * 1024)
    engine.knowsRanges = false
    #expect(await files.hand("/v1/projects/x", named: "a", to: .open) == .done)
    #expect(screen.seen["a"] == engine.content)
    #expect(engine.ranges.count == 1)
  }

  @Test func aLostPieceIsAskedForAgain() async throws {
    let place = try LocalFile.place(for: "a", in: folder)
    engine.content = Data("answer".utf8)
    engine.losses = 2
    try await engine.downloadFile("/v1/projects/x", from: FakeRelay.stranger, to: place, pause: .zero)
    #expect(try Data(contentsOf: place) == engine.content)
    engine.losses = 3
    await #expect(throws: LinkError.closed) {
      try await engine.downloadFile("/v1/projects/x", from: FakeRelay.stranger, to: place, pause: .zero)
    }
  }

  @Test func aFileThatIsTooLargeOrChangesOnTheWayIsNotOpened() async throws {
    engine.content = Data(count: PickedFiles.largest + 1)
    #expect(await files.hand("/v1/projects/x", named: "a", to: .open) == .tooLarge)
    engine.content = Data(count: 6 * 1024 * 1024)
    engine.onAsk = { [engine] in engine.content.append(0) }
    #expect(await files.hand("/v1/projects/x", named: "a", to: .open) == .failed)
    engine.onAsk = {}
    // Another part than was asked for, and one that never ends.
    for range in ["bytes 5-10/6", "bytes 0-6/1", "bytes 0-5/*", "nonsense"] {
      engine.claimedRange = range
      engine.content = Data(count: 6)
      #expect(await files.hand("/v1/projects/x", named: "a", to: .open) == .failed)
    }
    #expect(screen.seen.isEmpty && left.isEmpty)
  }

  @Test func whatNobodyWaitsForAnyMoreIsNotOpened() async throws {
    engine.content = Data("answer".utf8)
    let opening = Task { await files.hand("/v1/projects/x", named: "a", to: .open) }
    engine.onAsk = { opening.cancel() }
    #expect(await opening.value == .failed)
    #expect(screen.seen.isEmpty && left.isEmpty)
  }

  @Test(arguments: [
    "/v1/sessions/x", "/index.html", "https://example.com/v1/projects/", "/v1/projects/../sessions/x",
    "/v1/projects/%2e%2E/sessions/x", "/v1/projects/..\\sessions/x", "/v1/projects/.\t./sessions/x",
    "/v1/projects/%/x", "/v1/projects/" + String(repeating: "a", count: 9000),
  ])
  func onlyAProjectsFilesAreFetched(path: String) async {
    #expect(await files.hand(path, named: "a", to: .open) == .failed)
    #expect(engine.ranges.isEmpty)
  }

  @Test(arguments: [
    ("../../a.txt", "_.._a.txt"), ("a/\u{301}b", "a_\u{301}b"),
    ("/etc/passwd", "_etc_passwd"), (".hidden", "hidden"), ("", "file"),
    ("..", "file"), ("a\u{202E}txt.exe", "a_txt.exe"), ("a\u{0}b", "a_b"),
    (String(repeating: "é", count: 300) + ".pdf", String(repeating: "é", count: 98) + ".pdf"),
  ])
  func aNameNeverLeadsOutOfItsFolder(name: String, safe: String) async throws {
    engine.content = Data("a".utf8)
    #expect(await files.hand("/v1/projects/x", named: name, to: .open) == .done)
    #expect(screen.last?.lastPathComponent == safe)
    #expect(screen.last?.deletingLastPathComponent().deletingLastPathComponent().path == folder.path)
  }

  @Test func whatCannotBeReadIsNamedAndTheRestIsSent() async throws {
    screen.picks = [("a.txt", Bytes("hi".utf8))]
    screen.unreadable = ["cloud.heic"]
    let sent = await files.pick(from: .photos, original: false)
    #expect(sent.map(\.name) == ["a.txt"])
    #expect(screen.said == ["cloud.heic"])
    #expect(left.count == 1)
    #expect(picked.take(try #require(sent.first?.path)) == Data("hi".utf8))
    #expect(left.isEmpty)
  }

  @Test func whatIsTooLargeToSendIsNamedWithoutAPath() async throws {
    let url = try LocalFile.place(for: "a.zip", in: folder)
    try Data(count: PickedFiles.largest + 1).write(to: url)
    let file = picked.add(LocalFile(url: url, name: "a.zip", type: .zip))
    #expect(file == PhoneFile(name: "a.zip", type: "application/zip", size: PickedFiles.largest + 1, path: nil))
    #expect(left.isEmpty)
  }

  @Test func whatAnEarlierRunLeftIsDeleted() throws {
    _ = try LocalFile.place(for: "a", in: folder)
    #expect(left.count == 1)
    _ = PickedFiles(in: folder)
    #expect(left.isEmpty)
  }
}

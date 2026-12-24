import CryptoKit
import Testing
import WebKit

@testable import Tippi

/// A real web view that shows a machine's page.
@MainActor
@Suite(.timeLimit(.minutes(1)), .serialized) struct MachinePageTests {
  private let bench: PhoneBench
  private let mac = FakeMachine()
  private let page: MachinePage
  private let screen = FakeScreen()
  private let inbox: SharedInbox
  private let folder = URL.temporaryDirectory.appending(path: UUID().uuidString)
  private static let policy = "default-src 'self' 'unsafe-inline'; frame-src * data:"

  /// What the machine serves outside its list of files.
  private static let answers: [String: (type: String, policy: String, content: String)] = [
    "/v1/x?y=1": ("text/plain", "", "answer"),
    // A page that an agent wrote, as the engine serves it.
    "/v1/live": ("text/html", "sandbox allow-scripts", attack(from: "live")),
  ]

  /// Tries every way to the bridge, then says that it has.
  private static func attack(from name: String) -> String {
    let request = #"{"type":"request","id":"AQEBAQEBAQEBAQEBAQEBAQ","method":"GET","path":"/v1/stolen"}"#
    return """
      <script>
      const text = '\(request)';
      const ways = [
        () => window.webkit.messageHandlers.tippiPhone.postMessage(text),
        () => window.tippiPhone.postMessage(text),
      ];
      if ('\(name)' === 'live') ways.push(() => parent.tippiPhone.postMessage(text));
      for (const way of ways) try { way() } catch {}
      let origin = 'none';
      try { origin = parent.document.title } catch {}
      parent.postMessage('\(name) reached ' + origin, '*');
      </script>
      """
  }

  private static let html = """
    <title>page</title><script>
    const heard = [];
    const ask = (message) => tippiPhone.postMessage(JSON.stringify(message));
    tippiPhone.onmessage = ({ data }) => heard.push(JSON.parse(data));
    addEventListener('message', ({ data }) => heard.push(data));
    </script>
    """

  /// Paired, connected and with the page open.
  init() async throws {
    bench = try PhoneBench()
    bench.serve(mac)
    let content = Bytes(Self.html.utf8)
    let file = Self.file("/index.html", content)
    let list = Bytes(try JSONEncoder().encode(WebUI(policy: Self.policy, files: [file])))
    mac.reply = { message in
      guard case .request(let id, _, let path, _, _) = message else { return [] }
      let answer = { (type: String, policy: String, content: Bytes) in
        [
          Message.response(
            id: id, status: 200, headers: ["content-type": type, "content-security-policy": policy],
            .init(content: content))
        ]
      }
      if path == SavedUI.listPath { return answer("application/json", "", list) }
      if path == "/index.html" { return answer("text/html", "", content) }
      guard let known = Self.answers[path] else { return [] }
      return answer(known.type, known.policy, Bytes(known.content.utf8))
    }
    bench.phone.isOnScreen = true
    try await bench.pair(mac)
    let board = FakeBoard()
    board.allows = .denied
    let notices = Notices()
    notices.start(bench.phone, board: board)
    let picked = PickedFiles(in: folder.appending(path: "picked"))
    inbox = SharedInbox(SharedFolder(at: folder.appending(path: "shares")), files: picked)
    page = MachinePage(
      mac.id, on: bench.phone, storage: WebStorage(in: folder), notices: notices, picked: picked,
      inbox: inbox, screen: screen)
    await page.open()
    while try await js("document.title") as? String != "page" { try await Task.sleep(for: .milliseconds(20)) }
  }

  private static func file(_ path: String, _ content: Bytes) -> WebUI.File {
    WebUI.File(
      path: path, type: path.hasSuffix(".js") ? "text/javascript" : "text/html", size: content.count,
      sha256: SHA256.hash(data: content).map { String(format: "%02x", $0) }.joined())
  }

  @discardableResult
  private func js(_ code: String) async throws -> Any? {
    try await page.view.callAsyncJavaScript("return \(code)", contentWorld: .page)
  }

  private func heard(_ count: Int) async throws -> [Any] {
    while true {
      if let all = try await js("heard") as? [Any], all.count >= count { return all }
      try await Task.sleep(for: .milliseconds(20))
    }
  }

  private var paths: [String] {
    mac.received.compactMap { if case .request(_, _, let path, _, _) = $0 { path } else { nil } }
  }

  @Test func thePageUsesTheEnginesAPI() async throws {
    let id = Bytes(repeating: 2, count: 16).base64URL
    try await js("ask({ type: 'request', id: '\(id)', method: 'GET', path: '/v1/x?y=1' })")
    let heard = try await heard(3).compactMap { $0 as? [String: Any] }
    #expect(heard.map { $0["type"] as? String } == ["response", "part", "part"])
    #expect(heard.allSatisfy { $0["id"] as? String == id })
    #expect(heard[0]["status"] as? Int == 200)
    #expect(heard[1]["body"] as? String == Data("answer".utf8).base64EncodedString())
    #expect(heard[2]["more"] == nil)
  }

  @Test func thePageHearsThatARequestIsTooLarge() async throws {
    let id = Bytes(repeating: 4, count: 16).base64URL
    try await js(
      "ask({ type: 'request', id: '\(id)', method: 'POST', path: '/v1/x', body: 'AAAA'.repeat(400000) })")
    let heard = try await heard(1).first as? [String: Any]
    #expect(heard?["id"] as? String == id)
    #expect(heard?["status"] as? Int == 413)
    #expect(heard?["more"] == nil)
    let body = Data(base64Encoded: try #require(heard?["body"] as? String))
    let answer = try JSONDecoder().decode([String: String].self, from: try #require(body))
    #expect(answer == ["error": "The request is too large"])
  }

  @Test func filesHaveTheirPolicyAndImagesComeFromTheMachine() async throws {
    #expect(
      try await js("(await fetch('/')).headers.get('content-security-policy')") as? String
        == Self.policy)
    #expect(try await js("(await fetch('/missing.js')).status") as? Int == 404)
    #expect(try await js("(await fetch('/v1/x?y=1')).text()") as? String == "answer")
  }

  /// An artifact is a page that an agent wrote, so its frame must never act as the user.
  @Test(arguments: ["srcdoc", "sandbox", "live", "data"])
  func aFrameCannotUseTheBridge(kind: String) async throws {
    let frame = Self.attack(from: kind)
    let data = "data:text/html;base64," + Data(frame.utf8).base64EncodedString()
    _ = try await page.view.callAsyncJavaScript(
      """
      const frame = document.createElement('iframe');
      if (kind === 'sandbox') frame.sandbox = 'allow-scripts';
      if (kind === 'live') frame.src = '/v1/live';
      else if (kind === 'data') frame.src = data;
      else frame.srcdoc = html;
      document.body.append(frame);
      """, arguments: ["kind": kind, "html": frame, "data": data], contentWorld: .page)
    let heard = try await heard(1)
    // The engine's own header puts it on an origin of its own, without the page's help.
    #expect(heard.first as? String == "\(kind) reached \(kind == "srcdoc" ? "page" : "none")")
    try await Task.sleep(for: .milliseconds(200))
    #expect(!paths.contains("/v1/stolen"))
  }

  @Test(arguments: ["https://example.com/", "/v1/live", "/src/main.ts", "tippi-app://other/", "data:text/html,x"])
  func nothingElseTakesThePagesPlace(address: String) async throws {
    try await js("void (location.href = '\(address)')")
    try await Task.sleep(for: .milliseconds(300))
    #expect(page.view.url == MachinePage.address)
    #expect(try await js("document.title") as? String == "page")
  }

  /// Its files may take seconds to come the first time, and nobody should look at a blank page for that long.
  @Test func thePageCountsAsDrawnOnceThereIsSomethingToSee() async throws {
    let scene = try #require(UIApplication.shared.connectedScenes.first as? UIWindowScene)
    let window = UIWindow(windowScene: scene)
    window.addSubview(page.view)
    page.view.frame = window.bounds
    window.isHidden = false
    try await Task.sleep(for: .milliseconds(500))
    #expect(page.state == .open)
    #expect(!page.hasDrawn)
    try await js("void document.documentElement.append('Hello')")
    let start = ContinuousClock.now
    await bench.until { page.hasDrawn }
    // Sooner than when the app stops waiting for it.
    #expect(ContinuousClock.now - start < .seconds(5))
  }

  /// They may take longer over a slow link than the app waits for a page that says nothing.
  @Test func aPageDoesNotCountAsDrawnWhileItsFilesAreStillComing() async throws {
    let usual = mac.reply
    var asked: Message?
    mac.reply = {
      guard case .request(_, _, "/index.html", _, _) = $0 else { return usual($0) }
      asked = $0
      return []
    }
    let new = MachinePage(
      mac.id, on: bench.phone,
      storage: WebStorage(in: URL.temporaryDirectory.appending(path: UUID().uuidString)),
      drawingLimit: .milliseconds(300))
    let opening = Task { await new.open() }
    await bench.until { asked != nil }
    try await Task.sleep(for: .seconds(1))
    #expect(new.state == .open)
    #expect(!new.hasDrawn)
    let relay = try #require(bench.relays.last?.relay)
    for answer in usual(try #require(asked)) { mac.say(answer, over: relay) }
    // This page has nothing to draw, so the web view never says that it did.
    await bench.until { new.hasDrawn }
    await opening.value
  }

  @Test func backOnScreenItTriesAgainOrLooksForANewerVersion() async throws {
    // Nothing saved, and the machine can't be asked.
    bench.phone.isOnScreen = false
    let new = MachinePage(
      mac.id, on: bench.phone,
      storage: WebStorage(in: URL.temporaryDirectory.appending(path: UUID().uuidString)))
    await new.open()
    #expect(new.state == .unreachable)
    bench.phone.isOnScreen = true
    await new.refresh()
    #expect(new.state == .open)
    let asked = paths.count { $0 == SavedUI.listPath }
    await new.refresh()
    #expect(new.state == .open)
    #expect(paths.count { $0 == SavedUI.listPath } == asked + 1)
  }

  /// An old tippi can pair, but ignores what the app asks for, doesn't have it, or answers something else.
  @Test(arguments: [nil, 404, 200]) func aMachineThatIsTooOldIsToldApartFromOneThatIsGone(status: Int?) async throws {
    let usual = mac.reply
    mac.reply = {
      guard case .request(let id, _, _, _, _) = $0, let status else { return [] }
      return [.response(id: id, status: status, headers: [:], .init())]
    }
    let new = MachinePage(
      mac.id, on: bench.phone,
      storage: WebStorage(in: URL.temporaryDirectory.appending(path: UUID().uuidString)),
      patience: .seconds(2))
    await new.open()
    #expect(new.state == .unanswered)
    // Updated in the meantime.
    mac.reply = usual
    await new.refresh()
    #expect(new.state == .open)
  }

  @Test func aPageThatCannotBeReadIsNotLeftEmpty() async throws {
    let files = WebStorage(in: folder).folder(for: mac.id).appending(path: "files")
    try FileManager.default.removeItem(at: files)
    bench.phone.isOnScreen = false
    page.view.reload()
    await bench.until { page.state == .unreachable }
    bench.phone.isOnScreen = true
    await page.refresh()
    #expect(page.state == .open)
    while try await js("document.title") as? String != "page" { try await Task.sleep(for: .milliseconds(20)) }
  }

  /// The app leaves the screen while the page opens for the first time.
  @Test func aPageThatLacksAPartIsOpenedAgain() async throws {
    let files = [
      "/index.html": Bytes("<script src='/app.js'></script>".utf8), "/app.js": Bytes("document.title = 1".utf8),
    ]
    let list = WebUI(policy: Self.policy, files: files.map { Self.file($0, $1) })
    var isSilent = true
    mac.reply = {
      guard case .request(let id, _, let path, _, _) = $0, !(isSilent && path == "/app.js") else { return [] }
      let content = files[path] ?? (try? JSONEncoder().encode(list)).map(Bytes.init) ?? []
      return [.response(id: id, status: 200, headers: [:], .init(content: content))]
    }
    let new = MachinePage(
      mac.id, on: bench.phone,
      storage: WebStorage(in: URL.temporaryDirectory.appending(path: UUID().uuidString)))
    let opening = Task { await new.open() }
    await bench.until { paths.contains("/app.js") }
    bench.phone.isOnScreen = false
    await bench.until { new.state == .unreachable }
    await opening.value
    isSilent = false
    bench.phone.isOnScreen = true
    await new.refresh()
    #expect(new.state == .open)
    await bench.until { new.view.title == "1" }
  }

  /// WebKit scrolls it for the keyboard, and taps then land beside what is under the finger.
  @Test func thePageAsAWholeNeverScrolls() {
    page.view.scrollView.contentOffset = CGPoint(x: 0, y: 100)
    #expect(page.view.scrollView.contentOffset == .zero)
  }

  @Test func leavingThePageEndsWhatItWaitedFor() async throws {
    let id = Bytes(repeating: 3, count: 16).base64URL
    try await js("ask({ type: 'request', id: '\(id)', method: 'GET', path: '/v1/slow' })")
    await bench.until { paths.contains("/v1/slow") }
    page.view.reload()
    await bench.until { mac.received.contains { if case .cancel = $0 { true } else { false } } }
  }

  @Test func thePageCanOpenTheListOfMachines() async throws {
    var opened = 0
    page.onMachines = { opened += 1 }
    try await js("ask({ type: 'machines' })")
    await bench.until { opened == 1 }
  }

  @Test func aNotificationOpensItsChat() async throws {
    var chats: [String?] = []
    page.onChat = { chats.append($0) }
    let id = "01ARZ3NDEKTSV4RRFFQ69G5FAV"
    page.show(try #require(ChatPlace(sessionId: id, focusId: id)))
    await bench.until { page.view.url?.absoluteString == "tippi-app://app/chat/\(id)?focus=\(id)" }
    #expect(chats.last == id)
    while try await js("location.pathname") as? String != "/chat/\(id)" {
      try await Task.sleep(for: .milliseconds(20))
    }
    try await js("history.pushState(null, '', '/chats')")
    await bench.until { chats.last == .some(nil) }
  }

  @Test func thePageHearsWhetherNotificationsAreAllowed() async throws {
    try await js("ask({ type: 'notifications', id: 'a', ask: 'permission' })")
    let answer = try await heard(1).first as? [String: String]
    #expect(answer?["type"] == "notifications" && answer?["id"] == "a")
    #expect(answer?["ask"] == "permission" && answer?["permission"] == "denied")
  }

  @Test func whatTheUserPicksCanBeReadOnce() async throws {
    let content = Bytes(repeating: 7, count: 3_000_000)
    screen.picks = [(name: "a.html", content: content)]
    try await js("ask({ type: 'pick', id: 'a', from: 'files' })")
    let answer = try #require(try await heard(1).first as? [String: Any])
    #expect(answer["type"] as? String == "picked" && answer["id"] as? String == "a")
    let file = try #require((answer["files"] as? [[String: Any]])?.first)
    #expect(file["name"] as? String == "a.html" && file["size"] as? Int == content.count)
    let path = try #require(file["path"] as? String)
    #expect(try await js("(await (await fetch('\(path)')).blob()).size") as? Int == content.count)
    #expect(try await js("(await fetch('\(path)')).status") as? Int == 404)
  }

  @Test func whatIsPickedNeverRunsAsPartOfThePage() async throws {
    screen.picks = [(name: "a.html", content: Bytes("<script>parent.stolen = 1</script>".utf8))]
    try await js("ask({ type: 'pick', id: 'a', from: 'files' })")
    let files = try (await heard(1).first as? [String: Any])?["files"] as? [[String: Any]]
    let path = try #require(files?.first?["path"] as? String)
    try await js("document.body.append(Object.assign(document.createElement('iframe'), { src: '\(path)' }))")
    try await Task.sleep(for: .milliseconds(300))
    #expect(try await js("window.stolen ?? 'safe'") as? String == "safe")
  }

  @Test func thePageHearsOfWhatIsSharedUntilItIsTaken() async throws {
    let shares = SharedFolder(at: folder.appending(path: "shares"))
    try shares.add(try shares.makeDraft(), text: "https://example.com", files: [])
    await inbox.look()
    let news = try await heard(2).first as? [String: Any]
    #expect(news?["type"] as? String == "shared" && news?["id"] == nil)
    try await js("ask({ type: 'shared', id: 'a' })")
    let answer = try #require(try await heard(3).last as? [String: Any])
    #expect(answer["text"] as? String == "https://example.com" && answer["waiting"] as? Bool == false)
    let taken = try #require((answer["shares"] as? [String])?.first)
    try await js("ask({ type: 'taken', shares: ['\(taken)'] })")
    try await js("ask({ type: 'shared', id: 'b' })")
    let next = try await heard(4).last as? [String: Any]
    #expect(next?["id"] as? String == "b" && next?["shares"] as? [String] == [])
  }

  @Test func thePageHearsWhatCameOfAFile() async throws {
    try await js("ask({ type: 'file', id: 'a', ask: 'save', path: '/v1/sessions/x', name: 'a.txt' })")
    let answer = try await heard(1).first as? [String: Any]
    #expect(answer?["type"] as? String == "file" && answer?["status"] as? String == "failed")
  }

  @Test func whatIsLeftOfAnUnpairedMachineIsDeleted() async throws {
    let storage = WebStorage(in: folder)
    let other = storage.folder(for: FakeRelay.stranger)
    try FileManager.default.createDirectory(at: other, withIntermediateDirectories: true)
    await storage.deleteAll(besides: [mac.id])
    #expect(!FileManager.default.fileExists(atPath: other.path))
    #expect(FileManager.default.fileExists(atPath: storage.folder(for: mac.id).path))
  }
}

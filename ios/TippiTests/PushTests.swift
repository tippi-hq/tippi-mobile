import Foundation
import Testing
import UserNotifications

@testable import Tippi

/// The notifications on a pretend phone.
@MainActor
final class FakeBoard: NoticeBoard {
  private(set) var all: [(id: String, content: UNNotificationContent)] = []
  private(set) var added = 0
  var allows = UNAuthorizationStatus.notDetermined

  func allowed() async -> UNAuthorizationStatus { allows }

  /// It takes a moment, as iOS does, so what it says may be out of date.
  func shown() async -> [ShownNotice] {
    let shown = all.map { ShownNotice(id: $0.id, about: NoticeOrigin($0.content)) }
    try? await Task.sleep(for: .milliseconds(20))
    return shown
  }
  func add(_ notice: UNNotificationContent, id: String) async {
    all.append((id, notice))
    added += 1
  }
  func remove(_ ids: [String]) { all.removeAll { ids.contains($0.id) } }

  var bodies: [String] { all.map(\.content.body) }
}

/// What a push leads to, in the extension and in the app.
@MainActor
@Suite(.timeLimit(.minutes(1))) struct PushTests {
  private static let chat = "01ARZ3NDEKTSV4RRFFQ69G5FAV"
  private static let other = "01BX5ZZKBKACTAV9WEVGEMMVRZ"

  private let bench: PhoneBench
  private let mac = FakeMachine()
  private let board = FakeBoard()

  /// Paired, with the app closed.
  init() async throws {
    bench = try PhoneBench()
    bench.serve(mac)
    bench.phone.isOnScreen = true
    try await bench.pair(mac)
    bench.phone.isOnScreen = false
  }

  private func notice(_ id: String, chat: String = chat, body: String = "Send it?") -> [String: Any] {
    [
      "id": id, "type": "approval", "urgency": "time-sensitive", "sessionId": chat,
      "focusId": NSNull(), "title": "Ada", "body": body,
    ]
  }

  /// Has the machine tell this whenever it is asked for news.
  private func tell(_ notices: [[String: Any]], withdrawn: [String] = []) throws {
    let news = Bytes(
      try JSONSerialization.data(withJSONObject: ["notices": notices, "withdrawn": withdrawn]))
    mac.reply = {
      guard case .request(let id, let method, _, _, _) = $0 else { return [] }
      let isNews = method == "GET"
      return [
        .response(id: id, status: isNews ? 200 : 204, headers: [:], .init(content: isNews ? news : []))
      ]
    }
  }

  /// What the machine has heard, as "shown" and "withdrawn".
  private var told: [[String: [String]]] {
    mac.received.compactMap {
      guard case .request(_, "POST", "/v1/notifications/phone/news/told", _, let part) = $0 else {
        return nil
      }
      return try? JSONDecoder().decode([String: [String]].self, from: Data(part.content))
    }
  }

  /// Everything the extension does with one push. Returns what that push becomes.
  private func push(isLate: Bool = false) async throws -> UNNotificationContent {
    let machines = try #require(SavedMachines(bench.keychain))
    var content: UNNotificationContent?
    let push = PendingPush { content = $0 }
    if isLate { push.show() }
    await visit(machines).showNews(as: push, on: board)
    push.show()
    push.show()
    return try #require(content)
  }

  private func visit(_ machines: SavedMachines, isAppOnScreen: Bool = false) -> Visit {
    Visit(machines, over: FakeRelay { [bench] in bench.answer($0, $1) }) { isAppOnScreen }
  }

  @Test func aPushBecomesTheNews() async throws {
    try tell([notice("approval:1"), notice("task:2", body: "Done")])
    let first = try await push()
    #expect([first.title, first.subtitle, first.body] == ["Ada", "", "Send it?"])
    #expect(first.interruptionLevel == .timeSensitive)
    let origin = try #require(NoticeOrigin(first))
    #expect(origin.machine == mac.id)
    #expect(origin.chat.path == "/chat/\(Self.chat)")
    #expect(board.bodies == ["Done"])
    #expect(told == [["shown": ["approval:1", "task:2"], "withdrawn": []]])
  }

  @Test func newsThatComesAfterThePushWasShownIsAddedBesideIt() async throws {
    try tell([notice("approval:1")])
    #expect(try await push(isLate: true).body == "There’s news from one of your machines.")
    #expect(board.bodies == ["Send it?"])
    #expect(told == [["shown": ["approval:1"], "withdrawn": []]])
  }

  @Test func aNoticeCanTakeThePlaceOfOneThatIsOver() async throws {
    try tell([notice("question:0"), notice("question:1")])
    _ = try await push()
    try tell([notice("question:1", body: "Again?")], withdrawn: ["question:1"])
    #expect(try await push().body == "Again?")
    #expect(board.all.isEmpty)
  }

  @Test func aMachineCanNotBuryTheUserInNotices() async throws {
    try tell((0..<80).map { notice("task:\($0)") })
    _ = try await push()
    #expect(board.all.count == 49)
  }

  @Test func theVisitLeavesTheConnectionToAnAppOnScreen() async throws {
    try tell([notice("approval:1")])
    let machines = try #require(SavedMachines(bench.keychain))
    #expect(await visit(machines, isAppOnScreen: true).news(from: machines.all).isEmpty)
    #expect(await visit(machines).news(from: machines.all).count == 1)
  }

  @Test func whatIsOnThePhoneIsNotShownTwiceAndWhatIsOverGoes() async throws {
    try tell([notice("approval:1"), notice("task:2", body: "Done")])
    _ = try await push()
    // It never heard that they were shown.
    try tell([notice("task:2", body: "Done"), notice("task:3", body: "More")], withdrawn: ["approval:1"])
    #expect(try await push().body == "More")
    #expect(board.bodies == ["Done"])
    try tell([], withdrawn: ["task:2"])
    _ = try await push()
    #expect(board.all.isEmpty)
    #expect(told.last == ["shown": [], "withdrawn": ["task:2"]])
  }

  @Test(arguments: ["offline", "not_paired"])
  func withoutTheMachineThePushSaysOnlyThatThereIsNews(code: String) async throws {
    bench.refuse("send", as: code)
    #expect(try await push().body == "There’s news from one of your machines.")
    // The app deletes a pairing. The extension must not, because the app may be saving something.
    #expect(SavedMachines(bench.keychain)?.all.map(\.id) == [mac.id])
  }

  /// These would become part of an address.
  @Test(arguments: ["", "../../settings", "01ARZ3NDEKTSV4RRFFQ69G5FA?", "tippi-app://app/v1/phones"])
  func aNoticeThatLeadsElsewhereIsRefused(chat: String) async throws {
    try tell([notice("approval:1", chat: chat)])
    #expect(try await push().body == "There’s news from one of your machines.")
    #expect(told.isEmpty)
    #expect(ChatPlace(sessionId: Self.chat, focusId: chat) == nil)
  }

  @Test func onScreenTheAppShowsTheNewsButNotOfTheChatInView() async throws {
    try tell([notice("approval:1"), notice("task:2", chat: Self.other, body: "Done")])
    let notices = Notices()
    notices.start(bench.phone, board: board)
    bench.phone.isOnScreen = true
    notices.visible = (mac.id, Self.chat)
    await notices.showNews()
    #expect(board.bodies == ["Done"])
    #expect(told == [["shown": ["approval:1", "task:2"], "withdrawn": []]])
    notices.visible = (mac.id, Self.other)
    await bench.until { board.all.isEmpty }
  }

  @Test func openingTheAppTidiesUp() async throws {
    await board.add(UNNotificationContent(), id: "a push without news")
    try tell([notice("approval:1"), notice("approval:2")])
    _ = try await push()
    try tell([notice("approval:3")], withdrawn: ["approval:2"])
    let notices = Notices()
    notices.start(bench.phone, board: board)
    bench.phone.isOnScreen = true
    await notices.tidyUp()
    #expect(board.all.isEmpty)
    // The third still has to be shown, if the user leaves without seeing to it.
    #expect(told.last == ["shown": [], "withdrawn": ["approval:2"]])
  }

  @Test func onScreenTwoPushesAtOnceShowANoticeOnce() async throws {
    try tell([notice("approval:1")])
    let notices = Notices()
    notices.start(bench.phone, board: board)
    bench.phone.isOnScreen = true
    async let first: Void = notices.showNews()
    async let second: Void = notices.showNews()
    _ = await (first, second)
    #expect(board.added == 1)
  }

  @Test func onScreenNewsThatCanNotBeFetchedIsNotKeptQuiet() async throws {
    bench.refuse("send", as: "offline")
    let notices = Notices()
    notices.start(bench.phone, board: board)
    bench.phone.isOnScreen = true
    await notices.showNews()
    #expect(board.bodies == ["There’s news from one of your machines."])
  }

  @Test func theNoticesOfAnUnpairedMachineGo() async throws {
    try tell([notice("approval:1"), notice("approval:2")])
    _ = try await push()
    let notices = Notices()
    notices.start(bench.phone, board: board)
    await notices.arrange()
    #expect(board.all.count == 1)
    try bench.phone.unpair(try #require(bench.machines.all.first))
    await notices.arrange()
    #expect(board.all.isEmpty)
  }

  @Test func theExtensionLeavesTheConnectionToAnAppOnScreen() {
    OnScreen.set(true)
    #expect(OnScreen.isSet)
    OnScreen.set(false)
    #expect(!OnScreen.isSet)
  }
}

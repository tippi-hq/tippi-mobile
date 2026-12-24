import Foundation
import Testing

@testable import Tippi

@MainActor
@Suite(.timeLimit(.minutes(1))) struct RequestsTests {
  private let bench: PhoneBench
  private let mac = FakeMachine()
  private var phone: Phone { bench.phone }

  /// Collects what comes of a request.
  private final class Log {
    var answers: [Answer] = []
    var isOver: Bool { answers.last == .ended || answers.last == .lost }
  }

  /// Paired and connected.
  init() async throws {
    bench = try PhoneBench()
    bench.serve(mac)
    bench.phone.isOnScreen = true
    try await bench.pair(mac)
    await bench.until { [mac] in mac.received.count == 1 }
  }

  private var relay: FakeRelay { get throws { try #require(bench.relays.last?.relay) } }

  private var asked: [(id: String, Request, Message.Part)] {
    mac.received.compactMap {
      guard case .request(let id, let method, let path, let headers, let part) = $0 else { return nil }
      return (id, Request(method: method, path: path, headers: headers), part)
    }
  }

  private var cancelled: [String] {
    mac.received.compactMap { if case .cancel(let id) = $0 { id } else { nil } }
  }

  private func ask(_ request: Request = Request(path: "/v1/x"), into log: Log) -> String {
    phone.ask(request, of: mac.id) { log.answers.append($0) }
  }

  private func content(_ text: String, more: Bool = false) -> Message.Part {
    .init(content: Bytes(text.utf8), more: more)
  }

  @Test func anAnswerArrivesBitByBit() async throws {
    let log = Log()
    mac.reply = { [self] message in
      guard case .request(let id, _, _, _, _) = message else { return [] }
      return [
        .response(id: id, status: 200, headers: ["etag": "1"], content("one ", more: true)),
        .part(id: id, number: 1, .init(more: true)), .part(id: id, number: 2, content("two")),
      ]
    }
    _ = ask(Request(path: "/v1/x?y=1", headers: ["range": "bytes=0-"]), into: log)
    await bench.until { log.isOver }
    #expect(
      log.answers == [
        .started(status: 200, headers: ["etag": "1"]), .content(Bytes("one ".utf8)),
        .content(Bytes("two".utf8)), .ended,
      ])
    #expect(asked.first?.1 == Request(path: "/v1/x?y=1", headers: ["range": "bytes=0-"]))
  }

  @Test func aLargeRequestGoesInNumberedParts() async throws {
    let log = Log()
    let large = Primitives.random(100_000)
    _ = ask(Request(method: "POST", path: "/v1/x", content: large), into: log)
    await bench.until { mac.received.count == 4 }
    var together = try #require(asked.first?.2.content)
    for case .part(_, let number, let part) in mac.received {
      together += part.content
      #expect(part.more == (number == 1))
    }
    #expect(together == large)
  }

  /// The relay may drop a message. What is left must never pass for the whole.
  @Test(arguments: [2, 0, 1])
  func aHoleInAnAnswerEndsIt(number: Int) async throws {
    let log = Log()
    mac.reply = { [self] message in
      guard case .request(let id, _, _, _, _) = message else { return [] }
      return [
        .response(id: id, status: 200, headers: [:], content("a", more: true)),
        .part(id: id, number: 1, content("b", more: true)),
        .part(id: id, number: number == 2 ? 3 : number, content("d")),
      ]
    }
    let id = ask(into: log)
    await bench.until { log.isOver }
    #expect(log.answers.last == .lost)
    #expect(!log.answers.contains(.content(Bytes("d".utf8))))
    await bench.until { cancelled == [id] }
  }

  @Test func anAnswerWithoutItsStartIsNoAnswer() async throws {
    let log = Log()
    let id = ask(into: log)
    await bench.until { asked.count == 1 }
    mac.say(.part(id: id, number: 1, content("b")), over: try relay)
    await bench.until { log.isOver }
    #expect(log.answers == [.lost])
  }

  @Test func onlyTheMachineThatWasAskedMayAnswer() throws {
    let requests = Requests()
    let log = Log()
    let id = requests.ask(Request(path: "/"), of: mac.id, over: { throw LinkError.closed }) {
      log.answers.append($0)
    }
    let answer = Message.response(id: id, status: 200, headers: [:], .init())
    #expect(!requests.receive(answer, from: FakeRelay.stranger))
    #expect(!requests.receive(.part(id: id, number: 0, .init()), from: FakeRelay.stranger))
    #expect(requests.receive(.cancel(id: id), from: FakeRelay.stranger))
    #expect(log.answers.isEmpty)
    #expect(requests.receive(answer, from: mac.id))
    #expect(log.answers == [.started(status: 200, headers: [:]), .ended])
    // Nor may it answer twice.
    #expect(!requests.receive(answer, from: mac.id))
    #expect(log.answers.count == 2)
  }

  @Test func anAnswerStartsOnlyOnce() {
    let requests = Requests()
    let log = Log()
    let id = requests.ask(Request(path: "/"), of: mac.id, over: { throw LinkError.closed }) {
      log.answers.append($0)
    }
    let start = Message.response(id: id, status: 200, headers: [:], .init(more: true))
    #expect(requests.receive(start, from: mac.id))
    #expect(!requests.receive(start, from: mac.id))
    #expect(log.answers == [.started(status: 200, headers: [:])])
  }

  @Test func aCancelledRequestIsOverOnBothSides() async throws {
    let log = Log()
    let id = ask(into: log)
    await bench.until { asked.count == 1 }
    phone.cancel(id)
    await bench.until { cancelled == [id] }
    mac.say(.response(id: id, status: 200, headers: [:], .init()), over: try relay)
    // The machine hasn't heard yet, so it is told again.
    await bench.until { cancelled.count == 2 }
    #expect(log.answers.isEmpty)
  }

  @Test(arguments: ["cancel", "drop", "unpair", "leave"])
  func aRequestEndsWithWhateverCarriedIt(how: String) async throws {
    let log = Log()
    let id = ask(into: log)
    await bench.until { asked.count == 1 }
    switch how {
    case "cancel": mac.say(.cancel(id: id), over: try relay)
    case "drop": try relay.close()
    case "unpair": try phone.unpair(try #require(bench.machines.all.first))
    default: phone.isOnScreen = false
    }
    await bench.until { log.isOver }
    #expect(log.answers == [.lost])
  }

  @Test func unpairingOneMachineOfSeveralEndsItsRequests() async throws {
    let log = Log()
    _ = ask(into: log)
    await bench.until { asked.count == 1 }
    // The connection stays, for this one.
    let relay = try bench.address()
    try bench.machines.save(Bytes(repeating: 1, count: 32), for: FakeRelay.stranger, through: relay)
    try phone.unpair(try #require(bench.machines.all.first { $0.id == mac.id }))
    #expect(log.answers == [.lost])
  }

  @Test(arguments: [LinkError.offline, .sessionLost])
  func whatAMachineStillOwedIsLostOnceItIsGone(error: LinkError) async {
    let requests = Requests()
    let logs = [Log(), Log()]
    let id = requests.ask(
      Request(path: "/"), of: mac.id,
      over: { try await Task.sleep(for: .seconds(3600)); throw LinkError.closed }
    ) { logs[0].answers.append($0) }
    _ = requests.receive(.response(id: id, status: 200, headers: [:], .init(more: true)), from: mac.id)
    _ = requests.ask(Request(path: "/"), of: mac.id, over: { throw error }) {
      logs[1].answers.append($0)
    }
    await bench.until { logs.allSatisfy(\.isOver) }
    #expect(logs.map(\.answers.last) == [.lost, .lost])
  }

  @Test func aSilentMachineIsGivenUpOn() async throws {
    let requests = Requests(silenceLimit: .milliseconds(200))
    let logs = [Log(), Log()]
    let ids = logs.map { log in
      requests.ask(Request(path: "/"), of: mac.id, over: { try await Task.sleep(for: .seconds(3600)); throw LinkError.closed }) {
        log.answers.append($0)
      }
    }
    _ = requests.receive(
      .response(id: ids[0], status: 200, headers: [:], .init(more: true)), from: mac.id)
    for number in 1...4 {
      try await Task.sleep(for: .milliseconds(100))
      #expect(requests.receive(.part(id: ids[0], number: number, .init(more: true)), from: mac.id))
    }
    // Nothing else will come from it either.
    await bench.until { logs.allSatisfy(\.isOver) }
    #expect(logs.map(\.answers.last) == [.lost, .lost])
  }

  @Test func aDownloadIsWholeOrAnError() async throws {
    mac.reply = { [self] message in
      guard case .request(let id, _, let path, _, _) = message else { return [] }
      let start = { (status: Int, part: Message.Part) in
        Message.response(id: id, status: status, headers: [:], part)
      }
      switch path {
      case "/whole": return [start(200, content("a", more: true)), .part(id: id, number: 1, content("b"))]
      case "/cut": return [start(200, content("a", more: true)), .cancel(id: id)]
      case "/missing": return [start(404, content("no"))]
      case "/silent": return []
      case "/stops": return [start(200, content("a", more: true))]
      default:
        let part = Message.Part(content: Bytes(repeating: 0, count: 1024 * 1024), more: true)
        return [start(200, part)] + (1...10).map { .part(id: id, number: $0, part) }
      }
    }
    #expect(try await phone.download("/whole", from: mac.id) == Data("ab".utf8))
    for (path, error) in [("/cut", LinkError.closed), ("/missing", .refused), ("/endless", .refused)] {
      await #expect(throws: error) { try await phone.download(path, from: mac.id) }
    }
    for path in ["/silent", "/stops"] {
      await #expect(throws: LinkError.timeout) {
        try await phone.download(path, from: mac.id, patience: .milliseconds(200))
      }
    }
    // The machine stops working on the ones that nobody waits for any more.
    await bench.until { cancelled.count == 3 }
  }

  /// Each part would otherwise buy it more time.
  @Test func aSlowAnswerHasToBeWholeWithinTheLimit() async throws {
    mac.reply = { [self] message in
      guard case .request(let id, _, _, _, _) = message else { return [] }
      Task {
        for number in 1..<20 {
          try? await Task.sleep(for: .milliseconds(50))
          guard let relay = try? relay else { return }
          mac.say(.part(id: id, number: number, content("a", more: number < 19)), over: relay)
        }
      }
      return [.response(id: id, status: 200, headers: [:], content("a", more: true))]
    }
    await #expect(throws: LinkError.timeout) {
      try await phone.fetch(Request(path: "/slow"), from: mac.id, limit: .milliseconds(400))
    }
  }

  @Test func anAnswerCanBeAsLargeAsWasAskedForAndNoLarger() async throws {
    mac.reply = { [self] message in
      guard case .request(let id, _, _, _, _) = message else { return [] }
      return [.response(id: id, status: 200, headers: [:], content("1234"))]
    }
    let request = Request(path: "/v1/x")
    #expect(try await phone.fetch(request, from: mac.id, largest: 4).count == 4)
    await #expect(throws: LinkError.refused) {
      try await phone.fetch(request, from: mac.id, largest: 3)
    }
  }
}

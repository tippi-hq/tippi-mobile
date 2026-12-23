import Foundation
import Testing

@testable import Tippi

/// A relay that signs any device in, then answers each request however the test likes.
@MainActor
private final class FakeRelay: Socket {
  typealias Answer = (_ frame: RelayFrame, _ relay: FakeRelay) -> Void

  static let stranger = Identity()!.deviceID  // A fresh random seed always makes a key pair.
  private(set) var frames: [RelayFrame] = []
  private let answer: Answer
  private var waiting: [String] = []
  private var reader: CheckedContinuation<String, any Error>?
  private var isClosed = false

  init(_ answer: @escaping Answer) {
    self.answer = answer
    var challenge = RelayFrame(type: "challenge")
    challenge.nonce = Bytes(repeating: 1, count: 32).base64URL
    tell(challenge)
  }

  func tell(_ frame: RelayFrame) {
    if let text = try? frame.encoded() { tell(text) }
  }

  func tell(_ text: String) {
    guard let reader else { return waiting.append(text) }
    self.reader = nil
    reader.resume(returning: text)
  }

  func reply(_ type: String, to frame: RelayFrame, _ change: (inout RelayFrame) -> Void = { _ in }) {
    var reply = RelayFrame(type: type)
    reply.id = frame.id
    change(&reply)
    tell(reply)
  }

  func count(_ type: String) -> Int { frames.count { $0.type == type } }

  func send(_ text: String) {
    guard let frame = RelayFrame(text) else { return }
    if frame.type == "auth" { return tell(RelayFrame(type: "ready")) }
    frames.append(frame)
    answer(frame, self)
  }

  func receive() async throws -> String {
    if !waiting.isEmpty { return waiting.removeFirst() }
    if isClosed { throw LinkError.closed }
    return try await withCheckedThrowingContinuation { reader = $0 }
  }

  func close() {
    isClosed = true
    reader?.resume(throwing: LinkError.closed)
    reader = nil
  }
}

@MainActor
private final class Secrets: PeerSecrets {
  var all: [DeviceID: Bytes] = [:]
  func secret(for peer: DeviceID) -> Bytes? { all[peer] }
  func save(_ secret: Bytes, for peer: DeviceID) throws { all[peer] = secret }
  func delete(_ peer: DeviceID) { all[peer] = nil }
}

@MainActor
@Suite(.timeLimit(.minutes(1))) struct DeviceLinkTests {
  private let identity = Identity()!  // A fresh random seed always makes a key pair.
  private let secrets = Secrets()

  private func connect(_ relay: FakeRelay, onClosed: @escaping @MainActor () -> Void = {})
    async throws -> DeviceLink
  {
    let address = try #require(URL(string: "wss://relay.example.com").flatMap(RelayAddress.init))
    return try await DeviceLink.connect(
      to: address, as: identity, secrets: secrets,
      handlers: .init(onMessage: { $2() }, onUnpaired: { _ in }, onClosed: onClosed), over: relay)
  }

  private func code(_ text: String) throws -> PairingCode { try #require(PairingCode(text)) }

  @Test func addressesMatchTheVectors() throws {
    for vector in try load(Vectors.self, from: "v1").relaySignIns {
      let url = try #require(URL(string: vector.relayUrl))
      #expect(RelayAddress(url)?.host == vector.host)
    }
  }

  @Test(arguments: ["ws://relay.example.com", "https://relay.example.com", "relay.example.com", "wss://"])
  func addressesMustBeEncrypted(text: String) throws {
    #expect(URL(string: text).flatMap(RelayAddress.init) == nil)
  }

  @Test func aCodeForAnotherRelayIsRefused() async throws {
    let relay = FakeRelay { _, _ in }
    let link = try await connect(relay)
    let secret = Bytes(repeating: 2, count: 32).base64URL
    let other = try code(
      "tippi://pair?v=1&relay=wss%3A%2F%2Fother.example.com&host=\(FakeRelay.stranger.text)&secret=\(secret)")
    await #expect(throws: LinkError.differentRelay) { try await link.pair(with: other) }
    #expect(relay.frames.isEmpty)
  }

  @Test func theRelayGetsOneGuessAtATypedCode() async throws {
    let answer: FakeRelay.Answer = { frame, relay in
      switch frame.type {
      case "find": relay.reply("found", to: frame) { $0.host = FakeRelay.stranger.text }
      case "send":
        relay.reply("ok", to: frame)
        guard let start = frame.payload.flatMap(Bytes.init(base64URL:)).flatMap(Envelope.init) else {
          return
        }
        let guess = Envelope(.codeAnswer, sessionID: start.sessionID, body: Primitives.random(64))
        var message = RelayFrame(type: "message")
        message.from = FakeRelay.stranger.text
        message.payload = guess.bytes.base64URL
        relay.tell(message)
      default: relay.reply("ok", to: frame)
      }
    }
    let first = FakeRelay(answer)
    let link = try await connect(first)
    await #expect(throws: LinkError.codeWrong) { try await link.pair(with: try code("H0ST-1LE5")) }
    #expect(first.count("unpair") == 1)
    // The same code again, even after a new connection.
    let second = FakeRelay(answer)
    let again = try await connect(second)
    await #expect(throws: LinkError.codeUnknown) { try await again.pair(with: try code("host ile5")) }
    #expect(second.frames.isEmpty)
    #expect(secrets.all.isEmpty)
  }

  @Test func pairingEndsAtOnceWhenTheConnectionDrops() async throws {
    var closed = 0
    let relay = FakeRelay { frame, relay in
      if frame.type == "find" {
        relay.reply("found", to: frame) { $0.host = FakeRelay.stranger.text }
      } else {
        relay.reply("ok", to: frame)
        relay.close()
      }
    }
    let link = try await connect(relay) { closed += 1 }
    await #expect(throws: LinkError.closed) { try await link.pair(with: try code("DR0P-PED1")) }
    #expect(closed == 1)
  }

  @Test func onlyOnePairingRunsAtATime() async throws {
    let relay = FakeRelay { _, _ in }
    let link = try await connect(relay)
    let firstCode = try code("0NE0-0NE0")
    let first = Task { try await link.pair(with: firstCode) }
    while relay.frames.isEmpty { await Task.yield() }
    await #expect(throws: LinkError.busy) { try await link.pair(with: try code("TW00-TW00")) }
    link.close()
    await #expect(throws: LinkError.closed) { try await first.value }
  }

  @Test func aPeerThatUnpairsIsForgotten() async throws {
    let relay = FakeRelay { _, _ in }
    secrets.all[FakeRelay.stranger] = [1]
    let link = try await connect(relay)
    var unpaired = RelayFrame(type: "unpaired")
    unpaired.peer = FakeRelay.stranger.text
    relay.tell(unpaired)
    while !secrets.all.isEmpty { await Task.yield() }
    link.close()
  }

  @Test func strangersGetNoAnswer() async throws {
    let relay = FakeRelay { _, _ in }
    let link = try await connect(relay)
    var message = RelayFrame(type: "message")
    message.from = FakeRelay.stranger.text
    message.payload = Envelope(.record, sessionID: Bytes(repeating: 0, count: 16)).bytes.base64URL
    relay.tell(message)
    try await Task.sleep(for: .milliseconds(50))
    #expect(relay.frames.isEmpty)
    link.close()
  }

  @Test(arguments: ["{}", "nonsense", #"{"type":"new"}"#, #"{"type":"message","from":"x","payload":""}"#])
  func aRelayThatMakesNoSenseIsLeft(text: String) async throws {
    var closed = false
    let relay = FakeRelay { _, _ in }
    let link = try await connect(relay) { closed = true }
    relay.tell(text)
    while !closed { await Task.yield() }
    link.close()
  }

  @Test func requestsAreSpreadOut() async throws {
    let relay = FakeRelay { frame, relay in relay.reply("ok", to: frame) }
    let link = try await connect(relay)
    for _ in 0..<150 { Task { try? await link.unpair(FakeRelay.stranger) } }
    try await Task.sleep(for: .milliseconds(200))
    #expect((99...115).contains(relay.frames.count))
    link.close()
  }
}

import Foundation
import Testing

@testable import Tippi

@MainActor
private final class Secrets: PeerSecrets {
  var all: [DeviceID: Bytes] = [:]
  var isFull = false
  func secret(for peer: DeviceID) -> Bytes? { all[peer] }
  func save(_ secret: Bytes, for peer: DeviceID, through relay: RelayAddress) throws {
    guard !isFull else { throw LinkError.storageFailed }
    all[peer] = secret
  }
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
        relay.pass(guess, from: FakeRelay.stranger)
      default: relay.reply("ok", to: frame)
      }
    }
    let first = FakeRelay(answer)
    let link = try await connect(first)
    await #expect(throws: LinkError.codeWrong) { try await link.pair(with: try code("H0ST1L-E500")) }
    #expect(first.count("unpair") == 1)
    // The same code again, even after a new connection.
    let second = FakeRelay(answer)
    let again = try await connect(second)
    await #expect(throws: LinkError.codeUnknown) { try await again.pair(with: try code("hosti1 e5oo")) }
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
    await #expect(throws: LinkError.closed) { try await link.pair(with: try code("DR0PPE-D123")) }
    #expect(closed == 1)
  }

  @Test(arguments: [(nil, LinkError.closed), ("invite_invalid", .codeUnknown)])
  func anOldPairingOutlivesOnlyARefusal(refusal: String?, error: LinkError) async throws {
    let relay = FakeRelay { frame, relay in
      guard let refusal else { return relay.close() }
      relay.reply("error", to: frame) { $0.code = refusal }
    }
    let mac = FakeMachine()
    secrets.all[mac.id] = [1]
    let link = try await connect(relay)
    let code = PairingCode.scanned(try #require(mac.code()))
    await #expect(throws: error) { try await link.pair(with: code) }
    #expect(secrets.all.isEmpty == (refusal == nil))
  }

  @Test func aPairingThatCannotBeSavedIsUndone() async throws {
    let mac = FakeMachine()
    let relay = FakeRelay { [identity] in mac.answer($0, over: $1, to: identity.deviceID) }
    let link = try await connect(relay)
    secrets.isFull = true
    let code = PairingCode.scanned(try #require(mac.code()))
    await #expect(throws: LinkError.storageFailed) { try await link.pair(with: code) }
    #expect(!mac.isPaired)
    #expect(relay.count("confirm") == 0)
    link.close()
  }

  @Test func aSilentRelayIsNotWaitedForForever() async throws {
    let link = try await connect(FakeRelay { _, _ in })
    let answer = Task { try await link.unpair(FakeRelay.stranger) }
    let mac = FakeMachine()
    secrets.all[mac.id] = [1]
    let forgetful = try await connect(
      FakeRelay { frame, relay in if frame.type != "join" { relay.reply("ok", to: frame) } })
    let code = PairingCode.scanned(try #require(mac.code()))
    let pairing = Task { try await forgetful.pair(with: code) }
    await #expect(throws: LinkError.timeout) {
      _ = try await connect(FakeRelay(isSilent: true) { _, _ in })
    }
    await #expect(throws: LinkError.timeout) { try await answer.value }
    await #expect(throws: LinkError.timeout) { try await pairing.value }
    #expect(secrets.all.isEmpty)
  }

  @Test func aRelayMustChallengeProperly() async throws {
    let relay = FakeRelay(isSilent: true) { _, _ in }
    var challenge = RelayFrame(type: "challenge")
    challenge.nonce = Bytes(repeating: 1, count: 16).base64URL
    relay.tell(challenge)
    await #expect(throws: LinkError.signInFailed) { _ = try await connect(relay) }
    #expect(!relay.hasSignedIn)
  }

  @Test func onlyOnePairingRunsAtATime() async throws {
    let relay = FakeRelay { _, _ in }
    let link = try await connect(relay)
    let firstCode = try code("0NE00N-E000")
    let first = Task { try await link.pair(with: firstCode) }
    while relay.frames.isEmpty { await Task.yield() }
    await #expect(throws: LinkError.busy) { try await link.pair(with: try code("TW00TW-0000")) }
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
    relay.pass(Envelope(.record, sessionID: Bytes(repeating: 0, count: 16)), from: FakeRelay.stranger)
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
    let start = ContinuousClock.now
    for _ in 0..<150 { Task { try? await link.unpair(FakeRelay.stranger) } }
    while relay.frames.count < 99 { await Task.yield() }
    try await Task.sleep(for: .milliseconds(200))
    // 99 at once, then 40 each second.
    let allowed = 100 + Int((ContinuousClock.now - start) / .seconds(1) * 40)
    #expect(relay.frames.count <= allowed)
    link.close()
  }

  @Test func onlySoManyRequestsCanWait() async throws {
    let relay = FakeRelay { _, _ in }
    let link = try await connect(relay)
    var refused = 0
    for _ in 0..<1500 {
      Task {
        do { try await link.unpair(FakeRelay.stranger) } catch LinkError.busy { refused += 1 } catch {}
      }
    }
    while refused < 300 { try await Task.sleep(for: .milliseconds(5)) }
    link.close()
  }

  @Test(arguments: [
    ("offline", LinkError.offline), ("not_paired", .notPaired), ("invite_invalid", .codeUnknown),
    ("too_many_peers", .tooManyPeers), ("too_many_finds", .tooManyFinds),
    // Names of the app's own errors mean nothing when the relay says them.
    ("storageFailed", .refused), ("closed", .refused), ("", .refused),
  ])
  func relayErrorsAreRead(code: String, error: LinkError) { #expect(LinkError(relayCode: code) == error) }
}

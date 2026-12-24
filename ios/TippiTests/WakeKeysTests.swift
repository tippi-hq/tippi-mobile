import Foundation
import Testing

@testable import Tippi

@MainActor
@Suite(.timeLimit(.minutes(1))) struct WakeKeysTests {
  /// tippi's relay, as far as it hears from the phone.
  private actor PushServer {
    private(set) var heard: [(what: String, content: [String: String])] = []
    private(set) var hashes: [Data] = []
    var status = 204

    func set(_ status: Int) { self.status = status }
    func vouch(_ hash: Data) -> PushRelay.Proof {
      hashes.append(hash)
      return .init(keyID: "a2V5", attestation: Data([1, 2]))
    }
    func answer(_ request: URLRequest) -> Int {
      let content = request.httpBody.flatMap {
        try? JSONDecoder().decode([String: String].self, from: $0)
      }
      heard.append((request.url?.absoluteString ?? "", content ?? [:]))
      return status
    }
    var asked: [String] { heard.map { String($0.what.split(separator: "/").last ?? "") } }
  }

  private let bench: PhoneBench
  private let mac = FakeMachine()
  private let server = PushServer()
  private let clock = Clock()
  private let keys: WakeKeys

  private final class Clock { var now = Date(timeIntervalSince1970: 1_800_000_000) }

  init() async throws {
    bench = try PhoneBench()
    bench.serve(mac)
    mac.reply = {
      guard case .request(let id, _, _, _, _) = $0 else { return [] }
      return [.response(id: id, status: 204, headers: [:], .init())]
    }
    bench.phone.isOnScreen = true
    try await bench.pair(mac)
    let relay = PushRelay(
      at: try #require(URL(string: "wss://relay.tippi.dev")),
      prove: { [server] in await server.vouch($0) }, post: { [server] in await server.answer($0) })
    keys = WakeKeys(bench.phone, relay: relay) { [clock] in clock.now }
    keys.isAllowed = true
    keys.token = String(repeating: "ab", count: 32)
  }

  /// The keys that the machine was given.
  private var given: [String] {
    mac.received.compactMap {
      guard case .request(_, "PUT", "/v1/notifications/phone/key", _, let part) = $0 else { return nil }
      return try? JSONDecoder().decode([String: String].self, from: Data(part.content))["key"]
    }
  }

  @Test func aMachineCanWakeThisPhoneOnceTheRelayKnowsItsKey() async throws {
    await keys.settle()
    let key = try #require(bench.machines.all.first?.wake?.key.base64URL)
    let (address, content) = try #require(await server.heard.first)
    #expect(address == "https://relay.tippi.dev/v1/push/register")
    #expect(
      content == [
        "platform": "ios", "key": key, "token": String(repeating: "ab", count: 32), "keyId": "a2V5",
        "proof": "AQI=",
      ])
    #expect(given == [key])
    await keys.settle()
    #expect(await server.asked == ["register"])
    #expect(given.count == 1)
  }

  /// tippi cloud's own code makes the same hash of this.
  @Test func theProofCoversTheHostTheKeyAndTheToken() async throws {
    let relay = PushRelay(
      at: try #require(URL(string: "wss://relay.tippi.dev")),
      prove: { [server] in await server.vouch($0) }, post: { [server] in await server.answer($0) })
    try await relay.register(Bytes(repeating: 7, count: 32), token: String(repeating: "ab", count: 32))
    let hash = await server.hashes.first?.map { String(format: "%02x", $0) }.joined()
    #expect(hash == "3c9e0e2deffb96cd426cb229b002970d9e53730dc554a97a967bc7ff30f2007c")
  }

  @Test func itRegistersAgainForANewTokenAndEveryMonth() async throws {
    await keys.settle()
    keys.token = String(repeating: "cd", count: 32)
    await keys.settle()
    clock.now += 31 * 24 * 60 * 60
    await keys.settle()
    #expect(await server.asked == ["register", "register", "register"])
    #expect(Set(given).count == 1)
    // A clock that was set back changes nothing about that.
    clock.now -= 60 * 60
    await keys.settle()
    #expect(await server.asked.count == 4)
    // Again each time, because the machine may have dropped a key that no longer worked.
    #expect(given.count == 4)
  }

  @Test func aKeyIsForgottenWhenNotificationsAreOffOrTheMachineIsUnpaired() async throws {
    await keys.settle()
    let first = try #require(bench.machines.all.first?.wake?.key.base64URL)
    keys.isAllowed = false
    // The relay can't be reached at first.
    await server.set(503)
    await keys.settle()
    #expect(bench.machines.oldWakeKeys.count == 1)
    await server.set(204)
    await keys.settle()
    #expect(await server.heard.last?.content == ["key": first])
    #expect(bench.machines.all.first?.wake == nil && bench.machines.oldWakeKeys.isEmpty)
    keys.isAllowed = true
    await keys.settle()
    try bench.phone.unpair(try #require(bench.machines.all.first))
    await keys.settle()
    #expect(await server.asked.suffix(2) == ["register", "forget"])
  }

  @Test func aMachineThatIsPairedAnewIsGivenItsKeyAgain() async throws {
    await keys.settle()
    try await bench.pair(mac)
    await keys.settle()
    #expect(given.count == 2)
    #expect(Set(given).count == 1)
    #expect(await server.asked == ["register"])
  }

  @Test func whatTheRelayRefusesIsTriedAgainWithTheSameKey() async throws {
    await server.set(403)
    await keys.settle()
    #expect(given.isEmpty)
    let key = bench.machines.all.first?.wake?.key.base64URL
    await server.set(204)
    await keys.settle()
    #expect(given == [key])
  }

  @Test func aMachineThatIsAwayIsGivenItsKeyLater() async throws {
    let usual = bench.answer
    bench.refuse("send", as: "offline")
    await keys.settle()
    #expect(bench.machines.all.first?.wake?.isGiven == false)
    bench.answer = usual
    await keys.settle()
    #expect(await server.asked == ["register"])
    #expect(bench.machines.all.first?.wake?.isGiven == true)
  }
}

import Foundation
import Testing

@testable import Tippi

@MainActor
@Suite(.serialized, .timeLimit(.minutes(1))) final class PhoneTests {
  private let keychain = Keychain(name: "phone tests")
  private let installed = URL.temporaryDirectory.appending(path: UUID().uuidString)
  private let machines: Machines
  private var relays: [FakeRelay] = []
  private var hosts: [String] = []
  private var answer: FakeRelay.Answer = { frame, relay in relay.reply("ok", to: frame) }

  init() throws {
    try keychain.delete()
    machines = try Machines(keychain, installed: installed)
  }

  deinit {
    try? keychain.delete()
    try? FileManager.default.removeItem(at: installed)
  }

  private lazy var phone = {
    let phone = Phone(machines, name: "iPhone") { [weak self] address, _ in
      // Its phone may still try to connect once the test is over.
      guard let self else { return FakeRelay { _, _ in } }
      let relay = FakeRelay(answer)
      relays.append(relay)
      hosts.append(address.host)
      return relay
    }
    phone.isOnScreen = true
    return phone
  }()

  private func code(relay: String = "relay.example.com") throws -> ScannedCode {
    let secret = Primitives.random(32).base64URL
    return try #require(
      ScannedCode(
        "tippi://pair?v=1&relay=wss%3A%2F%2F\(relay)&host=\(FakeRelay.stranger.text)&secret=\(secret)"))
  }

  private func pairAlready() throws {
    try machines.use(#require(URL(string: "wss://relay.example.com")))
    try machines.save([1], for: FakeRelay.stranger)
  }

  private func until(_ condition: () -> Bool) async {
    while !condition() { try? await Task.sleep(for: .milliseconds(5)) }
  }

  private func refuse(_ type: String, as code: String) {
    answer = { frame, relay in
      if frame.type == type {
        relay.reply("error", to: frame) { $0.code = code }
      } else {
        relay.reply("ok", to: frame)
      }
    }
  }

  @Test func aLinkDoesNothingUntilTheUserAgrees() async throws {
    let code = try code()
    phone.ask(code)
    #expect(phone.pairing == .asking(code))
    await phone.answer(false)
    #expect(phone.pairing == .idle)
    // An answer to nothing is nothing.
    await phone.answer(true)
    #expect(relays.isEmpty)
  }

  @Test func aSecondLinkCannotReplaceTheOneOnScreen() async throws {
    let first = try code()
    phone.ask(first)
    phone.ask(try code(relay: "evil.example.com"))
    #expect(phone.pairing == .asking(first))
  }

  @Test func aCodeForAnotherRelayIsRefused() async throws {
    try pairAlready()
    phone.ask(try code(relay: "other.example.com"))
    await phone.answer(true)
    #expect(phone.pairing == .failed(.differentRelay))
    #expect(!hosts.contains("other.example.com"))
  }

  @Test func aFailedFirstPairingDoesNotTieThePhoneToThatRelay() async throws {
    refuse("join", as: "invite_invalid")
    phone.ask(try code())
    await phone.answer(true)
    #expect(phone.pairing == .failed(.codeUnknown))
    phone.ask(try code(relay: "other.example.com"))
    await phone.answer(true)
    #expect(phone.pairing == .failed(.codeUnknown))
    #expect(hosts == ["relay.example.com", "other.example.com"])
  }

  @Test func theFirstTypedCodeUsesTippisRelay() async throws {
    refuse("find", as: "invite_invalid")
    await phone.pair(with: try #require(PairingCode("ABCD-EFGH")))
    #expect(phone.pairing == .failed(.codeUnknown))
    #expect(hosts == ["relay.tippi.dev"])
  }

  @Test func aNewConnectionFollowsTooManyTries() async throws {
    try pairAlready()
    refuse("find", as: "too_many_finds")
    await phone.pair(with: try #require(PairingCode("ABCD-EFGJ")))
    #expect(phone.pairing == .failed(.tooManyFinds))
    await until { self.relays.count == 2 }
  }

  @Test func unpairingOfflineReachesTheRelayLater() async throws {
    try pairAlready()
    phone.isOnScreen = false
    try await phone.unpair(try #require(machines.all.first))
    #expect(machines.all.isEmpty)
    #expect(machines.leaving == [FakeRelay.stranger])
    phone.isOnScreen = true
    await until { self.machines.leaving.isEmpty }
    #expect(relays.first?.count("unpair") == 1)
  }

  @Test func aMachineThatUnpairedThisPhoneIsDropped() async throws {
    try pairAlready()
    refuse("send", as: "not_paired")
    _ = phone
    await until { self.machines.all.isEmpty }
  }

  @Test func theLinkClosesOffScreenAndComesBack() async throws {
    try pairAlready()
    _ = phone
    await until { self.relays.first?.count("send") ?? 0 > 0 }
    phone.isOnScreen = false
    phone.isOnScreen = true
    await until { self.relays.count == 2 && self.relays[1].count("send") > 0 }
  }

  @Test func aRelayThatKeepsHangingUpIsNotAskedAgainAtOnce() async throws {
    try pairAlready()
    answer = { _, relay in relay.close() }
    _ = phone
    try await Task.sleep(for: .milliseconds(500))
    #expect(relays.count == 1)
    await until { self.relays.count == 2 }
  }
}

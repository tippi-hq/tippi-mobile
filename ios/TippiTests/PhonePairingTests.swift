import Foundation
import Testing

@testable import Tippi

@MainActor
@Suite(.timeLimit(.minutes(1))) struct PhonePairingTests {
  private let bench: PhoneBench
  private let mac = FakeMachine()
  private var phone: Phone { bench.phone }
  private var machines: Machines { bench.machines }

  init() throws {
    bench = try PhoneBench()
    bench.serve(mac)
    bench.phone.isOnScreen = true
  }

  @Test func aScannedCodePairs() async throws {
    try await bench.pair(mac)
    #expect(phone.pairing == .idle)
    #expect(machines.all.map(\.id) == [mac.id])
    #expect(machines.secret(for: mac.id) == mac.pairSecret)
    let relay = try bench.address()
    #expect(machines.relay == relay)
    await bench.until { mac.received == [.name("iPhone")] }
    #expect(bench.relays.count == 1)
  }

  @Test func aTypedCodePairs() async throws {
    await phone.pair(with: try #require(PairingCode(mac.typedCode.lowercased())))
    #expect(phone.pairing == .idle)
    #expect(machines.secret(for: mac.id) == mac.pairSecret)
    await bench.until { mac.received == [.name("iPhone")] }
  }

  @Test func aPairingTheRelayDoesNotConfirmIsUndone() async throws {
    bench.refuse("confirm", as: "not_paired")
    try await bench.pair(mac)
    #expect(phone.pairing == .failed(.notPaired))
    #expect(machines.all.isEmpty)
    #expect(!mac.isPaired)
  }

  @Test func aLinkDoesNothingUntilTheUserAgrees() async throws {
    let code = try #require(mac.code())
    phone.ask(code)
    #expect(phone.pairing == .asking(code))
    await phone.answer(false)
    #expect(phone.pairing == .idle)
    // An answer to nothing is nothing.
    await phone.answer(true)
    #expect(bench.relays.isEmpty)
  }

  @Test func aSecondLinkCannotReplaceTheOneOnScreen() throws {
    let first = try #require(mac.code())
    phone.ask(first)
    phone.ask(try #require(FakeMachine().code(relay: "evil.example.com")))
    #expect(phone.pairing == .asking(first))
  }

  @Test func aCodeForAnotherRelayIsRefused() async throws {
    try await bench.pair(mac)
    try await bench.pair(FakeMachine(), relay: "other.example.com")
    #expect(phone.pairing == .failed(.differentRelay))
    #expect(!bench.hosts.contains("other.example.com"))
  }

  @Test func aFailedFirstPairingDoesNotTieThePhoneToThatRelay() async throws {
    bench.refuse("join", as: "invite_invalid")
    try await bench.pair(mac)
    #expect(phone.pairing == .failed(.codeUnknown))
    try await bench.pair(mac, relay: "other.example.com")
    #expect(phone.pairing == .failed(.codeUnknown))
    #expect(!phone.mayNeedToScan)
    #expect(bench.hosts == ["relay.example.com", "other.example.com"])
  }

  @Test func theFirstTypedCodeUsesTippisRelay() async throws {
    bench.refuse("find", as: "invite_invalid")
    await phone.pair(with: try #require(PairingCode("ABCDE-FGHIJ")))
    #expect(phone.pairing == .failed(.codeUnknown))
    #expect(phone.mayNeedToScan)
    #expect(bench.hosts == ["relay.tippi.dev"])
  }

  @Test func aNewConnectionFollowsTooManyTries() async throws {
    try await bench.pair(mac)
    bench.refuse("find", as: "too_many_finds")
    await phone.pair(with: try #require(PairingCode("ABCDE-FGHIK")))
    #expect(phone.pairing == .failed(.tooManyFinds))
    await bench.until { bench.relays.count == 2 }
    bench.refuse("find", as: "invite_invalid")
    await phone.pair(with: try #require(PairingCode("ABCDE-FGHIL")))
    #expect(phone.pairing == .failed(.codeUnknown))
    #expect(!phone.mayNeedToScan)
  }

  @Test func nothingIsPairedOffScreen() async throws {
    phone.isOnScreen = false
    try await bench.pair(mac)
    #expect(phone.pairing == .failed(.closed))
    #expect(bench.relays.isEmpty)
  }

  @Test func leavingTheAppEndsAPairingThatIsStillConnecting() async throws {
    bench.silentHosts = ["relay.example.com"]
    let start = ContinuousClock.now
    let pairing = Task { try await bench.pair(mac) }
    await bench.until { bench.relays.count == 1 }
    phone.isOnScreen = false
    phone.isOnScreen = true
    try await pairing.value
    #expect(phone.pairing == .failed(.signInFailed))
    #expect(ContinuousClock.now - start < .seconds(10))
  }

  @Test func aMachineThatUnpairsHalfwayIsNotPaired() async throws {
    let usual = bench.answer
    bench.answer = { frame, relay in
      if frame.type == "confirm" {
        var unpaired = RelayFrame(type: "unpaired")
        unpaired.peer = frame.peer
        relay.tell(unpaired)
      }
      usual(frame, relay)
    }
    try await bench.pair(mac)
    #expect(phone.pairing == .failed(.notPaired))
    #expect(machines.all.isEmpty)
  }

  @Test func theRelayOfAFailedPairingHearsNothingElse() async throws {
    let old = try bench.address("old.example.com")
    try machines.save([1], for: FakeRelay.stranger, through: old)
    try machines.leave(FakeRelay.stranger)
    bench.silentHosts = ["old.example.com"]
    bench.refuse("join", as: "invite_invalid")
    try await bench.pair(mac, relay: "new.example.com")
    let new = try #require(bench.relays.first { $0.host == "new.example.com" }).relay
    await bench.until { new.isClosed }
    #expect(new.count("unpair") == 0)
    #expect(machines.leaving == [FakeRelay.stranger])
  }
}

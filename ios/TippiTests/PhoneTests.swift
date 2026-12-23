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
    #expect(bench.hosts == ["relay.example.com", "other.example.com"])
  }

  @Test func theFirstTypedCodeUsesTippisRelay() async throws {
    bench.refuse("find", as: "invite_invalid")
    await phone.pair(with: try #require(PairingCode("ABCD-EFGH")))
    #expect(phone.pairing == .failed(.codeUnknown))
    #expect(bench.hosts == ["relay.tippi.dev"])
  }

  @Test func aNewConnectionFollowsTooManyTries() async throws {
    try await bench.pair(mac)
    bench.refuse("find", as: "too_many_finds")
    await phone.pair(with: try #require(PairingCode("ABCD-EFGJ")))
    #expect(phone.pairing == .failed(.tooManyFinds))
    await bench.until { bench.relays.count == 2 }
  }
}

@MainActor
@Suite(.timeLimit(.minutes(1))) struct PhoneConnectionTests {
  private let bench: PhoneBench
  private let mac = FakeMachine()
  private var phone: Phone { bench.phone }
  private var machines: Machines { bench.machines }

  init() throws { bench = try PhoneBench() }

  private func save(_ machine: DeviceID, relay: String = "relay.example.com") throws {
    try machines.save([1], for: machine, through: bench.address(relay))
  }

  @Test func theLinkClosesOffScreenAndComesBack() async throws {
    try save(mac.id)
    phone.isOnScreen = true
    await bench.until { bench.relays.first?.relay.count("send") ?? 0 > 0 }
    phone.isOnScreen = false
    #expect(bench.relays[0].relay.isClosed)
    phone.isOnScreen = true
    await bench.until { bench.relays.count == 2 && bench.relays[1].relay.count("send") > 0 }
  }

  @Test func aMachineThatUnpairedThisPhoneIsDropped() async throws {
    try save(mac.id)
    bench.refuse("send", as: "not_paired")
    phone.isOnScreen = true
    await bench.until { machines.all.isEmpty }
  }

  @Test func unpairingOfflineReachesTheRelayLater() async throws {
    try save(mac.id)
    try phone.unpair(try #require(machines.all.first))
    #expect(machines.all.isEmpty)
    #expect(machines.leaving == [mac.id])
    phone.isOnScreen = true
    await bench.until { machines.leaving.isEmpty }
    #expect(bench.relays.first?.relay.count("unpair") == 1)
    // Nobody is left to stay connected for.
    await bench.until { bench.relays[0].relay.isClosed }
  }

  @Test(arguments: ["send", "unpair"])
  func aRelayThatKeepsHangingUpIsNotAskedAgainAtOnce(type: String) async throws {
    try save(mac.id)
    if type == "unpair" { try machines.leave(mac.id) }
    bench.answer = { _, relay in relay.close() }
    phone.isOnScreen = true
    await bench.until { bench.relays.first?.relay.isClosed == true }
    let start = ContinuousClock.now
    await bench.until { bench.relays.count == 2 }
    #expect(ContinuousClock.now - start > .milliseconds(900))
  }

  @Test func aDeadOldRelayDoesNotHoldUpAPairing() async throws {
    try save(FakeRelay.stranger, relay: "old.example.com")
    try machines.leave(FakeRelay.stranger)
    bench.serve(mac)
    bench.silentHosts = ["old.example.com"]
    phone.isOnScreen = true
    await bench.until { bench.hosts == ["old.example.com"] }
    let start = ContinuousClock.now
    try await bench.pair(mac, relay: "new.example.com")
    #expect(ContinuousClock.now - start < .seconds(5))
    #expect(machines.all.map(\.id) == [mac.id])
    // Only the old relay knew the machine that left.
    #expect(bench.relays[1].relay.count("unpair") == 0)
  }

  @Test func leavingNeverEndsANewPairing() async throws {
    try save(mac.id)
    try machines.leave(mac.id)
    bench.serve(mac)
    bench.silentHosts = ["relay.example.com"]
    phone.isOnScreen = true
    await bench.until { bench.relays.count == 1 }
    let pairing = Task { try await bench.pair(mac) }
    await bench.until { phone.pairing == .underway }
    bench.relays[0].relay.letIn()
    try await pairing.value
    await bench.until { !mac.received.isEmpty }
    #expect(phone.pairing == .idle)
    #expect(machines.all.map(\.id) == [mac.id])
    #expect(mac.isPaired)
    #expect(bench.relays[0].relay.count("unpair") == 0)
  }

  @Test func aSlowLeavingNeverEndsANewPairing() async throws {
    for machine in [FakeRelay.stranger, mac.id] {
      try save(machine)
      try machines.leave(machine)
    }
    bench.serve(mac)
    let usual = bench.answer
    var held: RelayFrame?
    bench.answer = { frame, relay in
      if frame.peer == FakeRelay.stranger.text { held = frame } else { usual(frame, relay) }
    }
    phone.isOnScreen = true
    await bench.until { held != nil }
    try await bench.pair(mac)
    bench.relays[0].relay.reply("ok", to: try #require(held))
    await bench.until { !machines.leaving.contains(FakeRelay.stranger) }
    try await Task.sleep(for: .milliseconds(50))
    #expect(machines.all.map(\.id) == [mac.id])
    #expect(mac.isPaired)
  }

  @Test func aConnectionMadeForPairingServesEveryMachine() async throws {
    try save(FakeRelay.stranger)
    bench.serve(mac)
    let usual = bench.answer
    var greeted = 0
    bench.answer = { frame, relay in
      guard frame.to == FakeRelay.stranger.text else { return usual(frame, relay) }
      greeted += 1
      relay.reply("ok", to: frame)
    }
    bench.silentHosts = ["relay.example.com"]
    phone.isOnScreen = true
    await bench.until { bench.relays.count == 1 }
    let pairing = Task { try await bench.pair(mac) }
    await bench.until { phone.pairing == .underway }
    bench.relays[0].relay.letIn()
    try await pairing.value
    await bench.until { greeted > 0 && !mac.received.isEmpty }
    #expect(bench.relays.count == 1)
  }

  @Test func onlyOneConnectionIsEverOpen() async throws {
    try save(FakeRelay.stranger, relay: "old.example.com")
    try machines.leave(FakeRelay.stranger)
    bench.serve(mac)
    bench.silentHosts = ["old.example.com", "new.example.com"]
    phone.isOnScreen = true
    await bench.until { bench.relays.count == 1 }
    bench.relays[0].relay.close()
    let pairing = Task { try await bench.pair(mac, relay: "new.example.com") }
    await bench.until { bench.hosts.last == "new.example.com" }
    // Longer than the wait before the old relay would be tried again.
    try await Task.sleep(for: .milliseconds(2500))
    #expect(bench.hosts == ["old.example.com", "new.example.com"])
    bench.relays[1].relay.letIn()
    try await pairing.value
    #expect(machines.all.map(\.id) == [mac.id])
    phone.isOnScreen = false
    #expect(bench.relays.map(\.relay.isClosed) == [true, true])
  }

  @Test func theLastMachineCanBePairedAnewAfterAFailure() async throws {
    try save(mac.id)
    bench.refuse("send", as: "offline")
    phone.isOnScreen = true
    try await bench.pair(mac)
    #expect(phone.pairing == .failed(.offline))
    bench.serve(mac)
    try await bench.pair(mac)
    #expect(phone.pairing == .idle)
    #expect(machines.secret(for: mac.id) == mac.pairSecret)
  }
}

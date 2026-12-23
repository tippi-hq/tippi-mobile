import Foundation
import Testing

@testable import Tippi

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
    // Two seconds: it grows from the first failure on.
    #expect(ContinuousClock.now - start > .milliseconds(1500))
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
    // Waiting for the old relay would take 15 seconds.
    #expect(ContinuousClock.now - start < .seconds(10))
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

  @Test func aConnectionThatIsStillOpeningClosesOffScreen() async throws {
    try save(mac.id)
    bench.silentHosts = ["relay.example.com"]
    phone.isOnScreen = true
    await bench.until { bench.relays.count == 1 }
    phone.isOnScreen = false
    phone.isOnScreen = true
    await bench.until { bench.relays.count == 2 }
    let (old, new) = (bench.relays[0].relay, bench.relays[1].relay)
    #expect(old.isClosed && !new.isClosed)
    // The relay ends a phone's older connections whenever one signs in, so a late one would do harm.
    old.letIn()
    new.letIn()
    await bench.until { new.count("send") > 0 }
    #expect(!old.hasSignedIn && new.hasSignedIn)
  }

  @Test func theWaitStartsOverOnScreen() async throws {
    try save(mac.id)
    bench.answer = { _, relay in relay.close() }
    phone.isOnScreen = true
    await bench.until { bench.relays.first?.relay.isClosed == true }
    phone.isOnScreen = false
    phone.isOnScreen = true
    await bench.until { bench.relays.count == 2 && bench.relays[1].relay.isClosed }
    let start = ContinuousClock.now
    await bench.until { bench.relays.count == 3 }
    #expect(ContinuousClock.now - start < .seconds(3))
  }

  @Test func alreadyBeingOnScreenChangesNothing() async throws {
    try save(mac.id)
    bench.refuse("send", as: "offline")
    phone.isOnScreen = true
    await bench.until { bench.relays.first?.relay.count("send") == 1 }
    phone.isOnScreen = true
    try await Task.sleep(for: .milliseconds(50))
    #expect(bench.relays[0].relay.count("send") == 1)
  }

  @Test func oneLeavingThatFailsDoesNotHoldUpTheRest() async throws {
    for machine in [FakeRelay.stranger, mac.id] {
      try save(machine)
      try machines.leave(machine)
    }
    bench.answer = { frame, relay in
      if frame.peer == FakeRelay.stranger.text {
        relay.reply("error", to: frame) { $0.code = "internal" }
      } else {
        relay.reply("ok", to: frame)
      }
    }
    phone.isOnScreen = true
    await bench.until { machines.leaving == [FakeRelay.stranger] }
  }

  @Test func theLastLeavingDoesNotEndTheConnectionOfAPairing() async throws {
    try save(FakeRelay.stranger)
    try machines.leave(FakeRelay.stranger)
    bench.serve(mac)
    let usual = bench.answer
    var unpair: RelayFrame?
    var join: RelayFrame?
    bench.answer = { frame, relay in
      switch frame.type {
      case "unpair": unpair = frame
      case "join": join = frame
      default: usual(frame, relay)
      }
    }
    phone.isOnScreen = true
    await bench.until { unpair != nil }
    let pairing = Task { try await bench.pair(mac) }
    await bench.until { join != nil }
    let relay = bench.relays[0].relay
    relay.reply("ok", to: try #require(unpair))
    await bench.until { machines.leaving.isEmpty }
    try await Task.sleep(for: .milliseconds(50))
    usual(try #require(join), relay)
    try await pairing.value
    #expect(phone.pairing == .idle)
    #expect(machines.all.map(\.id) == [mac.id])
  }

  @Test func aLateRefusalNeverEndsANewPairing() async throws {
    bench.serve(mac)
    let usual = bench.answer
    var held: RelayFrame?
    bench.answer = { frame, relay in
      let envelope = frame.payload.flatMap(Bytes.init(base64URL:)).flatMap(Envelope.init)
      if held == nil, envelope?.kind == .record { held = frame } else { usual(frame, relay) }
    }
    phone.isOnScreen = true
    try await bench.pair(mac)
    await bench.until { held != nil }
    // The greeting of the first pairing is still on its way when the second one is done.
    try await bench.pair(mac)
    bench.relays[0].relay.reply("error", to: try #require(held)) { $0.code = "not_paired" }
    await bench.until { !mac.received.isEmpty }
    try await Task.sleep(for: .milliseconds(50))
    #expect(machines.secret(for: mac.id) == mac.pairSecret)
    #expect(mac.isPaired)
  }
}

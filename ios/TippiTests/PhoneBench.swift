import Foundation
import Testing

@testable import Tippi

/// A phone on a bench: its relays are pretend ones, and answer however the test likes.
@MainActor
final class PhoneBench {
  let machines: Machines
  private(set) var relays: [(host: String, relay: FakeRelay)] = []
  var answer: FakeRelay.Answer = { frame, relay in relay.reply("ok", to: frame) }
  /// Relays that let nobody in until they are told to.
  var silentHosts: Set<String> = []
  private let keychain = Keychain(name: UUID().uuidString)
  private let installed = URL.temporaryDirectory.appending(path: UUID().uuidString)

  init() throws { machines = try Machines(keychain, installed: installed) }

  deinit {
    try? keychain.delete()
    try? FileManager.default.removeItem(at: installed)
  }

  private(set) lazy var phone = Phone(machines, name: "iPhone") { [weak self] address, _ in
    // The phone may still try to connect once the test is over.
    guard let self else { return FakeRelay { _, _ in } }
    let relay = FakeRelay(isSilent: silentHosts.contains(address.host)) { [weak self] in
      self?.answer($0, $1)
    }
    relays.append((address.host, relay))
    return relay
  }

  var hosts: [String] { relays.map(\.host) }

  func address(_ host: String = "relay.example.com") throws -> RelayAddress {
    try #require(URL(string: "wss://\(host)").flatMap(RelayAddress.init))
  }

  /// Makes this the machine the relays know.
  func serve(_ machine: FakeMachine) {
    answer = { [machines] in machine.answer($0, over: $1, to: machines.identity.deviceID) }
  }

  func refuse(_ type: String, as code: String) {
    let usual = answer
    answer = { frame, relay in
      guard frame.type == type else { return usual(frame, relay) }
      relay.reply("error", to: frame) { $0.code = code }
    }
  }

  func pair(_ machine: FakeMachine, relay: String = "relay.example.com") async throws {
    phone.ask(try #require(machine.code(relay: relay)))
    await phone.answer(true)
  }

  func until(_ condition: () -> Bool) async {
    while !condition() { try? await Task.sleep(for: .milliseconds(5)) }
  }
}

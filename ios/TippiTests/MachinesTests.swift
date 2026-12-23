import Foundation
import Testing

@testable import Tippi

@MainActor
@Suite(.serialized) final class MachinesTests {
  private let keychain = Keychain(name: "tests")
  private let installed = URL.temporaryDirectory.appending(path: UUID().uuidString)
  private let machine = Identity()!.deviceID  // A fresh random seed always makes a key pair.
  private let relay = RelayAddress(URL(string: "wss://relay.example.com")!)!  // Both are valid.

  init() throws { try keychain.delete() }

  deinit {
    try? keychain.delete()
    try? FileManager.default.removeItem(at: installed)
  }

  private func open() throws -> Machines { try Machines(keychain, installed: installed) }

  @Test func everythingIsThereAfterARestart() throws {
    let before = try open()
    try before.save([1, 2, 3], for: machine, through: relay)
    try before.rename(machine, to: "Mac")
    try before.leave(FakeRelay.stranger)
    let after = try open()
    #expect(after.identity.deviceID == before.identity.deviceID)
    #expect(after.all == before.all)
    #expect(after.all.first?.name == "Mac")
    #expect(after.secret(for: machine) == [1, 2, 3])
    #expect(after.leaving == [FakeRelay.stranger])
    #expect(after.relay == relay)
  }

  @Test func pairingAgainKeepsTheName() throws {
    let machines = try open()
    try machines.save([1], for: machine, through: relay)
    try machines.rename(machine, to: "Mac")
    try machines.save([2], for: machine, through: relay)
    #expect(machines.all.map(\.name) == ["Mac"])
    #expect(machines.secret(for: machine) == [2])
  }

  @Test func pairingAgainEndsTheLeaving() throws {
    let machines = try open()
    try machines.save([1], for: machine, through: relay)
    try machines.leave(machine)
    #expect(machines.all.isEmpty)
    #expect(machines.leaving == [machine])
    try machines.save([2], for: machine, through: relay)
    #expect(machines.leaving.isEmpty)
  }

  @Test func anotherRelayNeverHearsWhoLeft() throws {
    let machines = try open()
    try machines.save([1], for: machine, through: relay)
    try machines.leave(machine)
    let other = try #require(URL(string: "wss://other.example.com").flatMap(RelayAddress.init))
    try machines.save([2], for: FakeRelay.stranger, through: other)
    #expect(machines.leaving.isEmpty)
    #expect(machines.relay == other)
  }

  @Test func strangersCauseNoWriting() throws {
    let machines = try open()
    try keychain.delete()
    try machines.delete(machine)
    try machines.setLeft(machine)
    try machines.rename(machine, to: "Mac")
    #expect(try keychain.read() == nil)
  }

  @Test func deletingTheAppDeletesItsKeys() throws {
    let before = try open()
    try before.save([1], for: machine, through: relay)
    try FileManager.default.removeItem(at: installed)
    let after = try open()
    #expect(after.all.isEmpty)
    #expect(after.identity.deviceID != before.identity.deviceID)
  }

  @Test func damagedDataIsNeverReplaced() throws {
    _ = try open()
    let damaged = Data("not what was saved".utf8)
    try keychain.write(damaged)
    #expect(throws: LinkError.storageFailed) { try open() }
    #expect(try keychain.read() == damaged)
  }

  @Test func theKeychainItemStaysOnThisPhone() throws {
    _ = try open()
    var found: CFTypeRef?
    let query: [CFString: Any] = [
      kSecClass: kSecClassGenericPassword, kSecAttrAccount: "tests", kSecReturnAttributes: true,
      kSecAttrSynchronizable: kSecAttrSynchronizableAny,
    ]
    #expect(SecItemCopyMatching(query as CFDictionary, &found) == errSecSuccess)
    let item = try #require(found as? [CFString: Any])
    let access = try #require(item[kSecAttrAccessible] as? String)
    #expect(access == kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly as String)
    #expect(item[kSecAttrSynchronizable] as? Bool != true)
  }
}

@Suite struct MessageTests {
  private func name(_ json: String) -> Message? { Message(Bytes(json.utf8)) }

  @Test func namesArrive() throws {
    #expect(try Message(Message.name("Naveen's Mac").encoded()) == .name("Naveen's Mac"))
  }

  @Test func namesCannotUpsetTheScreen() {
    #expect(name(#"{"type":"name","name":" a\n\u202eb\u0000 "}"#) == .name("ab"))
    let long = String(repeating: "x", count: 5000)
    #expect(name(#"{"type":"name","name":"\#(long)"}"#) == .name(String(long.prefix(64))))
    // One letter, as far as Swift is concerned.
    let tall = "a" + String(repeating: "\u{301}", count: 5000)
    #expect(name(#"{"type":"name","name":"\#(tall)"}"#) == .name("a" + String(repeating: "\u{301}", count: 63)))
  }

  @Test(arguments: [
    "", "[]", #"{"type":"name"}"#, #"{"type":"name","name":" "}"#, #"{"type":"name","name":5}"#,
    #"{"type":"new","name":"x"}"#,
  ])
  func anythingElseIsNoMessage(json: String) { #expect(name(json) == nil) }
}

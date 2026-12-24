import Foundation
import Observation

/// A computer or server this phone is paired with.
struct Machine: Codable, Equatable, Identifiable {
  let id: DeviceID
  fileprivate(set) var secret: Bytes
  /// What the machine calls itself. Nil until it has said so.
  fileprivate(set) var name: String?
  /// What it can wake this phone with. Nil until the user allows notifications.
  fileprivate(set) var wake: Wake?

  /// A random key, which tippi's own relay knows this phone by.
  struct Wake: Codable, Equatable {
    var key = Primitives.random(32)
    /// The push token that the relay has for this key, and since when. Nil until it has one.
    var token: String?
    var registeredAt: Date?
    /// Whether the machine has the key.
    var isGiven = false
  }
}

/// All that this app keeps in the Keychain.
private struct Saved: Codable {
  var seed: Bytes
  /// The relay that all machines use, the ones leaving too. A phone uses only one.
  var relay: RelayAddress?
  var all: [Machine] = []
  /// Unpaired here, but the relay hasn't heard yet.
  var leaving: [DeviceID] = []
  /// Wake keys that tippi's relay has yet to forget. Optional, because older versions didn't save it.
  var oldWakeKeys: [Bytes]?

  mutating func drop(_ machine: DeviceID) {
    if let wake = all.first(where: { $0.id == machine })?.wake { retire(wake) }
    all.removeAll { $0.id == machine }
  }

  mutating func retire(_ wake: Machine.Wake) { oldWakeKeys = (oldWakeKeys ?? []) + [wake.key] }
}

/// Who this phone is, and which machines it is paired with. All of it is one item in the Keychain, so it
/// is never half saved.
@MainActor
@Observable
final class Machines: PeerSecrets {
  let identity: Identity
  @ObservationIgnored private let keychain: Keychain
  private var saved: Saved

  var all: [Machine] { saved.all }
  var relay: RelayAddress? { saved.relay }
  var leaving: [DeviceID] { saved.leaving }
  var oldWakeKeys: [Bytes] { saved.oldWakeKeys ?? [] }

  /// `installed` is a file that exists while the app is installed. The Keychain outlives the app, but
  /// whoever deletes the app expects its keys to go too.
  init(_ keychain: Keychain, installed: URL) throws {
    if !FileManager.default.fileExists(atPath: installed.path) {
      try keychain.delete()
      // Readable on a locked phone, or its keys would be deleted when a push wakes the app.
      try Data().write(to: installed, options: .noFileProtection)
    }
    if let data = try keychain.read() {
      // Damaged data throws instead of starting over, because that would unpair everything.
      guard let saved = try? JSONDecoder().decode(Saved.self, from: data),
        let identity = Identity(seed: saved.seed)
      else { throw LinkError.storageFailed }
      (self.saved, self.identity) = (saved, identity)
    } else {
      guard let identity = Identity() else { throw LinkError.storageFailed }
      let saved = Saved(seed: identity.seed)
      try keychain.write(JSONEncoder().encode(saved))
      (self.saved, self.identity) = (saved, identity)
    }
    self.keychain = keychain
  }

  func secret(for machine: DeviceID) -> Bytes? {
    saved.all.first { $0.id == machine }?.secret
  }

  func save(_ secret: Bytes, for machine: DeviceID, through relay: RelayAddress) throws {
    try change {
      // Nothing connects to the old relay any more, so nobody there can be told.
      if $0.relay != relay { $0.leaving = [] }
      $0.relay = relay
      $0.leaving.removeAll { $0 == machine }
      if let index = $0.all.firstIndex(where: { $0.id == machine }) {
        $0.all[index].secret = secret
        // The machine may have thrown the key away with the old pairing.
        $0.all[index].wake?.isGiven = false
      } else {
        $0.all.append(Machine(id: machine, secret: secret))
      }
    }
  }

  func delete(_ machine: DeviceID) throws {
    guard secret(for: machine) != nil else { return }
    try change { $0.drop(machine) }
  }

  func rename(_ machine: DeviceID, to name: String) throws {
    guard let index = saved.all.firstIndex(where: { $0.id == machine }),
      saved.all[index].name != name
    else { return }
    try change { $0.all[index].name = name }
  }

  /// Unpairs a machine here. The relay still has to hear about it.
  func leave(_ machine: DeviceID) throws {
    try change {
      $0.drop(machine)
      if !$0.leaving.contains(machine) { $0.leaving.append(machine) }
    }
  }

  /// Notes that the relay has heard about an unpairing.
  func setLeft(_ machine: DeviceID) throws {
    guard saved.leaving.contains(machine) else { return }
    try change { $0.leaving.removeAll { $0 == machine } }
  }

  /// Without one, the machine can't wake this phone any more, once tippi's relay has heard.
  func setWake(_ wake: Machine.Wake?, for machine: DeviceID) throws {
    guard let index = saved.all.firstIndex(where: { $0.id == machine }) else {
      throw LinkError.notPaired
    }
    try change {
      if wake == nil, let old = $0.all[index].wake { $0.retire(old) }
      $0.all[index].wake = wake
    }
  }

  /// Notes that tippi's relay has forgotten a key.
  func setForgotten(_ wakeKey: Bytes) throws {
    try change { $0.oldWakeKeys?.removeAll { $0 == wakeKey } }
  }

  private func change(_ edit: (inout Saved) -> Void) throws {
    var changed = saved
    edit(&changed)
    try keychain.write(JSONEncoder().encode(changed))
    saved = changed
  }
}

/// The same machines for the notification extension, which only reads them. It is another process: were it
/// to save something as well, it could undo what the app has just saved.
@MainActor
final class SavedMachines: PeerSecrets {
  let identity: Identity
  let relay: RelayAddress
  private(set) var all: [Machine]

  /// Nil if there are none, or if they can't be read yet because the phone has just been restarted.
  init?(_ keychain: Keychain) {
    guard let data = try? keychain.read(),
      let saved = try? JSONDecoder().decode(Saved.self, from: data),
      let identity = Identity(seed: saved.seed), let relay = saved.relay, !saved.all.isEmpty
    else { return nil }
    (self.identity, self.relay, all) = (identity, relay, saved.all)
  }

  func secret(for peer: DeviceID) -> Bytes? { all.first { $0.id == peer }?.secret }

  /// The extension never pairs.
  func save(_ secret: Bytes, for peer: DeviceID, through relay: RelayAddress) throws {
    throw LinkError.storageFailed
  }

  /// Only here. The app finds out by itself, and then deletes it.
  func delete(_ peer: DeviceID) { all.removeAll { $0.id == peer } }
}

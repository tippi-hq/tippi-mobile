import Foundation
import Observation

/// A computer or server this phone is paired with.
struct Machine: Codable, Equatable, Identifiable {
  let id: DeviceID
  fileprivate(set) var secret: Bytes
  /// What the machine calls itself. Nil until it has said so.
  fileprivate(set) var name: String?
}

/// Who this phone is, and which machines it is paired with. All of it is one item in the Keychain, so it
/// is never half saved.
@MainActor
@Observable
final class Machines: PeerSecrets {
  private struct Saved: Codable {
    var seed: Bytes
    /// The relay that all machines use, the ones leaving too. A phone uses only one.
    var relay: RelayAddress?
    var all: [Machine] = []
    /// Unpaired here, but the relay hasn't heard yet.
    var leaving: [DeviceID] = []
  }

  let identity: Identity
  @ObservationIgnored private let keychain: Keychain
  private var saved: Saved

  var all: [Machine] { saved.all }
  var relay: RelayAddress? { saved.relay }
  var leaving: [DeviceID] { saved.leaving }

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
      } else {
        $0.all.append(Machine(id: machine, secret: secret))
      }
    }
  }

  func delete(_ machine: DeviceID) throws {
    guard secret(for: machine) != nil else { return }
    try change { $0.all.removeAll { $0.id == machine } }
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
      $0.all.removeAll { $0.id == machine }
      if !$0.leaving.contains(machine) { $0.leaving.append(machine) }
    }
  }

  /// Notes that the relay has heard about an unpairing.
  func setLeft(_ machine: DeviceID) throws {
    guard saved.leaving.contains(machine) else { return }
    try change { $0.leaving.removeAll { $0 == machine } }
  }

  private func change(_ edit: (inout Saved) -> Void) throws {
    var changed = saved
    edit(&changed)
    try keychain.write(JSONEncoder().encode(changed))
    saved = changed
  }
}

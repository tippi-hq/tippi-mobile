import Foundation
import Observation

/// This phone among its machines: pairs with them, and stays connected while the app is open.
@MainActor
@Observable
final class Phone {
  enum Pairing: Equatable {
    case idle
    /// The code came from outside the app or from the camera, so the user is asked first.
    case asking(ScannedCode)
    case underway
    case failed(LinkError)
  }

  /// tippi's own relay. A typed code can't name one, so the first one typed is looked for here.
  private static let tippiRelay = URL(string: "wss://relay.tippi.dev")

  let machines: Machines
  private(set) var pairing = Pairing.idle
  /// Whether the app is on screen. The link is closed the rest of the time, because iOS would freeze it.
  var isOnScreen = false {
    didSet { isOnScreen ? stayConnected() : disconnect() }
  }

  @ObservationIgnored private let name: String
  @ObservationIgnored private let makeSocket: @MainActor (RelayAddress, DeviceID) -> any Socket
  @ObservationIgnored private var link: DeviceLink?
  @ObservationIgnored private var opening: Task<DeviceLink, any Error>?
  @ObservationIgnored private var reconnecting: Task<Void, Never>?

  init(
    _ machines: Machines, name: String,
    makeSocket: @escaping @MainActor (RelayAddress, DeviceID) -> any Socket = {
      SystemSocket($0, deviceID: $1)
    }
  ) {
    self.machines = machines
    self.name = name
    self.makeSocket = makeSocket
  }

  // MARK: Pairing

  /// Takes a code from a link or the camera. It only asks: nothing happens until the user agrees.
  func ask(_ code: ScannedCode) {
    // A second code must not take the place of the one the user is looking at.
    switch pairing {
    case .idle, .failed: pairing = .asking(code)
    case .asking, .underway: break
    }
  }

  /// The user's answer to the code they were asked about.
  func answer(_ agreed: Bool) async {
    guard case .asking(let code) = pairing else { return }
    pairing = .idle
    if agreed { await pair(with: .scanned(code)) }
  }

  func pair(with code: PairingCode) async {
    guard pairing != .underway else { return }
    pairing = .underway
    do throws(LinkError) {
      try await finish(code)
      pairing = .idle
    } catch {
      // The relay counts tries for each connection, so the next one needs a new one.
      if machines.all.isEmpty || error == .tooManyFinds { disconnect() }
      pairing = .failed(error)
    }
    stayConnected()
  }

  /// Forgets why the last pairing failed, once the user has moved on.
  func clearFailure() {
    if case .failed = pairing { pairing = .idle }
  }

  /// Ends a pairing. The machine is told now, or else the next time the phone connects.
  func unpair(_ machine: Machine) async throws {
    try machines.setLeaving(machine.id, true)
    try machines.delete(machine.id)
    if let link { await leave(machine.id, over: link) }
    disconnectIfUnused()
  }

  private func finish(_ code: PairingCode) async throws(LinkError) {
    do {
      let relay = try relay(for: code)
      let link = try await connection(to: relay)
      try machines.use(relay)
      let machine = try await link.pair(with: code)
      Task { await greet(machine, over: link) }
    } catch let error as LinkError {
      throw error
    } catch {
      throw .storageFailed
    }
  }

  private func relay(for code: PairingCode) throws -> URL {
    let current = machines.all.isEmpty ? nil : machines.relay
    switch code {
    case .scanned(let code):
      if let current, RelayAddress(current) != RelayAddress(code.relay) {
        throw LinkError.differentRelay
      }
      return code.relay
    case .typed:
      guard let relay = current ?? Self.tippiRelay else { throw LinkError.refused }
      return relay
    }
  }

  // MARK: The connection

  /// Opens the one connection to the relay, or joins whoever is opening it already.
  private func connection(to relay: URL) async throws -> DeviceLink {
    guard let address = RelayAddress(relay) else { throw LinkError.refused }
    if let link = try await opening?.value ?? link {
      if link.relay == address { return link }
      // Left from machines that are all unpaired now.
      disconnect()
    }
    let handlers = DeviceLink.Handlers(
      onMessage: { [weak self] in self?.receive($1, from: $0, done: $2) },
      onUnpaired: { [weak self] _ in self?.disconnectIfUnused() },
      onClosed: { [weak self] in self?.connectionClosed() })
    let socket = makeSocket(address, machines.identity.deviceID)
    let opening = Task { [machines] in
      try await DeviceLink.connect(
        to: address, as: machines.identity, secrets: machines, handlers: handlers, over: socket)
    }
    self.opening = opening
    defer { self.opening = nil }
    let link = try await opening.value
    // It may have ended before this line was reached.
    guard link.isOpen, isOnScreen else {
      link.close()
      throw LinkError.closed
    }
    self.link = link
    return link
  }

  /// Connects, and tries again for as long as the app is on screen and has machines.
  private func stayConnected(after delay: Duration = .zero) {
    guard reconnecting == nil else { return }
    reconnecting = Task {
      var wait = delay
      while true {
        try? await Task.sleep(for: wait)
        // Whoever cancelled this may have started another one, so it isn't this one's to clear.
        if Task.isCancelled { return }
        guard isOnScreen, link == nil, let relay = machines.relay,
          !machines.all.isEmpty || !machines.leaving.isEmpty
        else { break }
        do {
          let link = try await connection(to: relay)
          for machine in machines.leaving { await leave(machine, over: link) }
          for machine in machines.all { Task { await greet(machine.id, over: link) } }
          disconnectIfUnused()
        } catch {
          wait = min(max(wait * 2, .seconds(1)), .seconds(30))
        }
      }
      reconnecting = nil
    }
  }

  private func disconnect() {
    reconnecting?.cancel()
    reconnecting = nil
    link?.close()
  }

  /// Without machines, the next pairing may well use another relay.
  private func disconnectIfUnused() {
    if machines.all.isEmpty, pairing != .underway { disconnect() }
  }

  private func connectionClosed() {
    link = nil
    // Not at once, or a relay that keeps ending connections would be asked again and again.
    stayConnected(after: .seconds(1))
  }

  // MARK: Messages

  /// Says this phone's name. That also finds out whether the machine is still paired.
  private func greet(_ machine: DeviceID, over link: DeviceLink) async {
    do {
      try await link.send(Message.name(name).encoded(), to: machine)
    } catch LinkError.notPaired {
      // It unpaired this phone while the phone wasn't connected.
      try? await link.unpair(machine)
      disconnectIfUnused()
    } catch {
      // It isn't connected. It hears the name the next time.
    }
  }

  private func leave(_ machine: DeviceID, over link: DeviceLink) async {
    do {
      try await link.unpair(machine)
      try machines.setLeaving(machine, false)
    } catch {
      // It stays on the list, so the next connection tries again.
    }
  }

  private func receive(_ message: Bytes, from machine: DeviceID, done: @MainActor () -> Void) {
    if case .name(let name) = Message(message) {
      // Not saying it arrived makes the machine send it again.
      guard (try? machines.rename(machine, to: name)) != nil else { return }
    }
    done()
  }
}

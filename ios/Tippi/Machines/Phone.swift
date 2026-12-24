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
  private static let tippiRelay = URL(string: "wss://relay.tippi.dev").flatMap(RelayAddress.init)

  let machines: Machines
  private(set) var pairing = Pairing.idle
  /// Whether a typed code may have failed because it is on a relay that only its QR code can name.
  private(set) var mayNeedToScan = false
  /// Whether the app is on screen. The link is closed the rest of the time, because iOS would freeze it.
  var isOnScreen = false {
    didSet {
      guard isOnScreen != oldValue else { return }
      // The network may well be back, and someone is waiting now.
      pause = Self.pauses.shortest
      if isOnScreen { settle() } else { disconnect() }
    }
  }

  /// One try at being connected, from opening to closing. Only the newest one counts.
  private final class Attempt {
    let relay: RelayAddress
    let socket: any Socket
    let startedAt = ContinuousClock.now
    var opening: Task<DeviceLink, any Error>?
    var link: DeviceLink?

    init(_ relay: RelayAddress, over socket: any Socket) {
      self.relay = relay
      self.socket = socket
    }
  }

  private static let pauses = (shortest: Duration.seconds(1), longest: Duration.seconds(30))

  @ObservationIgnored private let name: String
  @ObservationIgnored private let makeSocket: @MainActor (RelayAddress, DeviceID) -> any Socket
  @ObservationIgnored private let requests = Requests()
  @ObservationIgnored private var attempt: Attempt?
  @ObservationIgnored private var retrying: Task<Void, Never>?
  /// How long to wait before the next try. It grows while connections fail or don't last.
  @ObservationIgnored private var pause = pauses.shortest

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
    mayNeedToScan = false
    do {
      _ = try await connection(to: relay(for: code)).pair(with: code)
      pairing = .idle
    } catch {
      let error = error as? LinkError ?? .refused
      // The relay counts tries for each connection, so the next one needs a new one.
      if error == .tooManyFinds { disconnect() }
      if case .typed = code, machines.all.isEmpty {
        mayNeedToScan = [.codeUnknown, .closed, .timeout, .signInFailed].contains(error)
      }
      pairing = .failed(error)
    }
    settle()
  }

  /// Forgets why the last pairing failed, once the user has moved on.
  func clearFailure() {
    if case .failed = pairing { pairing = .idle }
  }

  /// Ends a pairing. The machine is told now, or else the next time the phone connects.
  func unpair(_ machine: Machine) throws {
    try machines.leave(machine.id)
    requests.lose(machine.id)
    settle()
  }

  private func relay(for code: PairingCode) throws -> RelayAddress {
    let current = machines.all.isEmpty ? nil : machines.relay
    switch code {
    case .scanned(let code):
      guard let relay = RelayAddress(code.relay) else { throw LinkError.refused }
      if let current, current != relay { throw LinkError.differentRelay }
      return relay
    case .typed:
      guard let relay = current ?? Self.tippiRelay else { throw LinkError.refused }
      return relay
    }
  }

  // MARK: Requests

  /// Asks a paired machine for something. Returns an ID to cancel it with.
  func ask(_ request: Request, of machine: DeviceID, onAnswer: @escaping Requests.OnAnswer)
    -> String
  {
    requests.ask(request, of: machine, over: { try await self.link() }, onAnswer: onAnswer)
  }

  /// Gives up on a request, and tells the machine to stop working on it.
  func cancel(_ id: String) {
    if let machine = requests.cancel(id) { stop(id, at: machine) }
  }

  private func link() async throws -> DeviceLink {
    guard let relay = machines.relay else { throw LinkError.closed }
    return try await connection(to: relay)
  }

  private func stop(_ id: String, at machine: DeviceID) {
    guard let link = attempt?.link else { return }
    // If it doesn't arrive, the machine finds out by itself that nobody is listening.
    Task { try? await link.send(Message.cancel(id: id).encoded(), to: machine) }
  }

  // MARK: The connection

  private var isNeeded: Bool { !machines.all.isEmpty || !machines.leaving.isEmpty }

  /// Gets to the connection this phone should have, after anything that may have changed that. A pairing
  /// under way has the connection to itself until it is over.
  private func settle() {
    guard pairing != .underway else { return }
    if let attempt, !isNeeded || attempt.relay != machines.relay { disconnect() }
    if let link = attempt?.link {
      catchUp(over: link)
    } else {
      connect(after: .zero)
    }
  }

  private func connect(after wait: Duration) {
    retrying?.cancel()
    retrying = Task {
      try? await Task.sleep(for: wait)
      guard !Task.isCancelled, attempt == nil, pairing != .underway, isNeeded,
        let relay = machines.relay
      else { return }
      // If it fails, `ended` tries again.
      _ = try? await connection(to: relay)
    }
  }

  /// Returns the connection to this relay, and opens it first if need be.
  private func connection(to relay: RelayAddress) async throws -> DeviceLink {
    guard isOnScreen else { throw LinkError.closed }
    if let attempt, attempt.relay == relay, let opening = attempt.opening {
      return try await opening.value
    }
    disconnect()
    let new = Attempt(relay, over: makeSocket(relay, machines.identity.deviceID))
    attempt = new
    let opening = Task { try await open(new) }
    new.opening = opening
    return try await opening.value
  }

  private func open(_ new: Attempt) async throws -> DeviceLink {
    do {
      let link = try await DeviceLink.connect(
        to: new.relay, as: machines.identity, secrets: machines,
        handlers: .init(
          onMessage: { [weak self] in self?.receive($1, from: $0, done: $2) },
          onUnpaired: { [weak self] in
            self?.requests.lose($0)
            self?.disconnectIfUnneeded()
          },
          onClosed: { [weak self, weak new] in if let new { self?.ended(new) } }),
        over: new.socket)
      // It may have ended already, or something newer may count now.
      guard attempt === new, link.isOpen else {
        link.close()
        throw LinkError.closed
      }
      new.link = link
      catchUp(over: link)
      return link
    } catch {
      ended(new)
      throw error
    }
  }

  private func disconnect() {
    retrying?.cancel()
    let old = attempt
    // Cleared first, so that closing it doesn't count as something to recover from.
    attempt = nil
    // Without one, those who ask are the ones waiting for the next.
    if old != nil { requests.lose() }
    old?.link?.close()
    // Without a link it is still signing in. The relay would end this phone's newer connection for it.
    old?.socket.close()
  }

  private func disconnectIfUnneeded() {
    if !isNeeded, pairing != .underway { disconnect() }
  }

  private func ended(_ old: Attempt) {
    guard attempt === old else { return }
    attempt = nil
    requests.lose()
    let hasLasted = ContinuousClock.now - old.startedAt > Self.pauses.longest
    pause = hasLasted ? Self.pauses.shortest : min(pause * 2, Self.pauses.longest)
    connect(after: pause)
  }

  // MARK: Messages

  /// Does what had to wait for a connection: tells the machines that were unpaired, and greets the rest.
  private func catchUp(over link: DeviceLink) {
    guard pairing != .underway else { return }
    for machine in machines.all { Task { await greet(machine, over: link) } }
    Task {
      for machine in machines.leaving {
        // Looked at again each time, because it may have been paired anew in the meantime.
        guard pairing != .underway else { return }
        guard machines.leaving.contains(machine) else { continue }
        do {
          try await link.unpair(machine)
          try machines.setLeft(machine)
        } catch {
          // It stays on the list, and the next connection tries again.
          guard link.isOpen else { return }
        }
      }
      disconnectIfUnneeded()
    }
  }

  /// Says this phone's name. That also finds out whether the machine is still paired.
  private func greet(_ machine: Machine, over link: DeviceLink) async {
    do {
      try await link.send(Message.name(name).encoded(), to: machine.id)
    } catch LinkError.notPaired {
      // It unpaired this phone while the phone wasn't connected, unless this is about an older pairing.
      guard pairing != .underway, machines.secret(for: machine.id) == machine.secret else { return }
      try? await link.unpair(machine.id)
      disconnectIfUnneeded()
    } catch {
      // It isn't connected. It hears the name the next time.
    }
  }

  private func receive(_ message: Bytes, from machine: DeviceID, done: @MainActor () -> Void) {
    let message = Message(message)
    if case .name(let name) = message {
      // Not saying it arrived makes the machine send it again.
      guard (try? machines.rename(machine, to: name)) != nil else { return }
    }
    done()
    guard let message, !requests.receive(message, from: machine) else { return }
    switch message {
    case .response(let id, _, _, _), .part(let id, _, _): stop(id, at: machine)
    case .name, .request, .cancel: break
    }
  }
}

import Foundation

/// Sees to it that each paired machine can wake this phone while the user wants that, and none otherwise.
/// Whatever fails is tried again the next time the app is opened.
@MainActor
final class WakeKeys {
  /// tippi's relay forgets a phone after 90 days.
  private static let lasts = TimeInterval(30 * 24 * 60 * 60)

  private let phone: Phone
  private let relay: PushRelay
  private let now: () -> Date
  private var isSettling = false
  private var isAskedAgain = false
  /// The push token, once Apple has given this phone one.
  var token: String?
  /// Whether the user wants to be notified.
  var isAllowed = false

  init(_ phone: Phone, relay: PushRelay = PushRelay(), now: @escaping () -> Date = { Date() }) {
    (self.phone, self.relay, self.now) = (phone, relay, now)
  }

  func settle() async {
    // Once more afterwards, because something has changed since that one began.
    guard !isSettling else { return isAskedAgain = true }
    isSettling = true
    repeat {
      isAskedAgain = false
      for id in phone.machines.all.map(\.id) {
        // Looked up again each time, because it may have been unpaired or paired anew in the meantime.
        guard let machine = phone.machines.all.first(where: { $0.id == id }) else { continue }
        if isAllowed { try? await arrange(machine) } else { try? stop(machine) }
      }
      for key in phone.machines.oldWakeKeys {
        guard (try? await relay.forget(key)) != nil else { break }
        try? phone.machines.setForgotten(key)
      }
    } while isAskedAgain
    isSettling = false
  }

  private func stop(_ machine: Machine) throws {
    if machine.wake != nil { try phone.machines.setWake(nil, for: machine.id) }
  }

  private func arrange(_ machine: Machine) async throws {
    guard let token else { return }
    var wake = machine.wake ?? Machine.Wake()
    // A clock that was set back would otherwise put it off for as long.
    let isRecent = wake.registeredAt.map { (0..<Self.lasts) ~= now().timeIntervalSince($0) } ?? false
    if !isRecent || wake.token != token {
      // Kept first, so that a key the relay may know is never lost.
      try phone.machines.setWake(wake, for: machine.id)
      try await relay.register(wake.key, token: token)
      (wake.token, wake.registeredAt, wake.isGiven) = (token, now(), false)
      try save(wake, for: machine)
    }
    guard !wake.isGiven else { return }
    let content = try JSONEncoder().encode(["key": wake.key.base64URL])
    let request = Request(
      method: "PUT", path: "/v1/notifications/phone/key",
      headers: ["content-type": "application/json"], content: Bytes(content))
    try await phone.fetch(request, from: machine.id)
    wake.isGiven = true
    try save(wake, for: machine)
  }

  /// Unless it was unpaired or paired anew in the meantime.
  private func save(_ wake: Machine.Wake, for machine: Machine) throws {
    let current = phone.machines.all.first { $0.id == machine.id }
    guard current?.secret == machine.secret, current?.wake?.key == wake.key else {
      throw LinkError.notPaired
    }
    try phone.machines.setWake(wake, for: machine.id)
  }
}

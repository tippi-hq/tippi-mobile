import SwiftUI

@main
struct TippiApp: App {
  @Environment(\.scenePhase) private var scenePhase
  /// Nil if the Keychain can't be read. Starting over instead would lose every pairing.
  @State private var phone: Phone?

  init() { _phone = State(initialValue: Self.openPhone()) }

  var body: some Scene {
    WindowGroup {
      Group {
        if let phone {
          RootView(phone: phone)
        } else {
          ContentUnavailableView(
            "tippi can't read its keys", systemImage: "key.slash",
            description: Text("Restart your phone, then open tippi again."))
        }
      }
      .onOpenURL { url in
        if let code = ScannedCode(url.absoluteString) { phone?.ask(code) }
      }
      .onChange(of: scenePhase, initial: true) {
        // iOS can start the app before the phone is first unlocked, when there are no keys to read yet.
        if phone == nil, scenePhase == .active { phone = Self.openPhone() }
        // Inactive is only a moment, such as an alert or the app switcher.
        if scenePhase != .inactive { phone?.isOnScreen = scenePhase == .active }
      }
    }
  }

  private static func openPhone() -> Phone? {
    let installed = URL.libraryDirectory.appending(path: "installed")
    let machines = try? Machines(Keychain(name: "machines"), installed: installed)
    return machines.map { Phone($0, name: UIDevice.current.name) }
  }
}

/// Pairing until there is a machine, then the machines.
struct RootView: View {
  let phone: Phone
  /// Whether the pairing screen is open on top of the machines.
  @State private var isAdding = false

  var body: some View {
    Group {
      // A machine is saved shortly before its pairing is finished.
      if phone.machines.all.isEmpty || phone.pairing == .underway && !isAdding {
        PairingView(phone: phone)
      } else {
        MachinesView(phone: phone, isAdding: $isAdding)
      }
    }
    .modifier(PairingQuestion(phone: phone, isOnTop: !isAdding || phone.machines.all.isEmpty))
    // The pairing screen is then the only one, and nothing is on top of it.
    .onChange(of: phone.machines.all.isEmpty) { if phone.machines.all.isEmpty { isAdding = false } }
    .onChange(of: phone.pairing) { before, now in
      if before == .underway, now == .idle { isAdding = false }
      // A link can start a pairing from here too, and its result has to be seen. So does that of one whose
      // screen was swiped away.
      switch now {
      case .underway, .failed: if !phone.machines.all.isEmpty { isAdding = true }
      case .idle, .asking: break
      }
    }
  }
}

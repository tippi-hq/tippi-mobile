import SwiftUI

@main
struct TippiApp: App {
  @Environment(\.scenePhase) private var scenePhase
  /// Nil if the Keychain can't be read. Starting over instead would lose every pairing.
  @State private var phone: Phone?

  init() {
    let installed = URL.libraryDirectory.appending(path: "installed")
    let machines = try? Machines(Keychain(name: "machines"), installed: installed)
    _phone = State(initialValue: machines.map { Phone($0, name: UIDevice.current.name) })
  }

  var body: some Scene {
    WindowGroup {
      if let phone {
        RootView(phone: phone)
          .onOpenURL { url in
            if let code = ScannedCode(url.absoluteString) { phone.ask(code) }
          }
          .onChange(of: scenePhase, initial: true) {
            // Inactive is only a moment, such as an alert or the app switcher.
            if scenePhase != .inactive { phone.isOnScreen = scenePhase == .active }
          }
      } else {
        ContentUnavailableView(
          "tippi can't read its keys", systemImage: "key.slash",
          description: Text("Restart your phone, then open tippi again."))
      }
    }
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
    .modifier(PairingQuestion(phone: phone, isOnTop: !isAdding))
    .onChange(of: phone.pairing) { before, now in
      // A link can start a pairing from here too, and its result has to be seen.
      if now == .underway, !phone.machines.all.isEmpty { isAdding = true }
      if before == .underway, now == .idle { isAdding = false }
    }
  }
}

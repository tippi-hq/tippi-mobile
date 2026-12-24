import SwiftUI

@main
struct TippiApp: App {
  @UIApplicationDelegateAdaptor private var delegate: AppDelegate
  @Environment(\.scenePhase) private var scenePhase
  /// Nil if the Keychain can't be read. Starting over instead would lose every pairing.
  @State private var phone: Phone?

  init() { _phone = State(initialValue: Self.openPhone()) }

  var body: some Scene {
    WindowGroup {
      Group {
        if let phone {
          RootView(phone: phone, iconMenu: .shared)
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

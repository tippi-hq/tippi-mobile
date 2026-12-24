import SwiftUI

/// Pairing until there is a machine, then the web UI of one of them.
struct RootView: View {
  /// What is open on top of the web UI.
  enum Sheet: Identifiable {
    case machines, pairing
    var id: Self { self }
  }

  let phone: Phone
  let iconMenu: IconMenu
  let notices: Notices
  private let storage = WebStorage()
  @State private var sheet: Sheet?
  @State private var page: MachinePage?
  /// Until the app is on screen, the phone connects to nothing.
  @State private var hasAppeared = false
  /// The machine whose web UI was open last.
  @AppStorage("machine") private var chosen = ""

  private var machines: [Machine] { phone.machines.all }
  private var current: Machine? { machines.first { $0.id.text == chosen } ?? machines.first }

  var body: some View {
    Group {
      // A machine is saved shortly before its pairing is finished.
      if let current, phone.pairing != .underway || sheet == .pairing {
        if let page, page.machine == current.id {
          MachinePageView(page: page, machine: current) { sheet = .machines }
        } else {
          // Not nothing, because SwiftUI doesn't start a task for that.
          ProgressView()
        }
      } else {
        PairingView(phone: phone)
      }
    }
    .modifier(PairingQuestion(phone: phone, isOnTop: sheet == nil))
    .sheet(item: $sheet, onDismiss: phone.clearFailure) { shown in
      switch shown {
      case .machines:
        MachinesView(phone: phone, current: current?.id, onChoose: choose) { sheet = .pairing }
          .modifier(PairingQuestion(phone: phone))
      case .pairing: PairingView(phone: phone).modifier(PairingQuestion(phone: phone))
      }
    }
    .task(id: hasAppeared ? current?.id : nil) { await openPage() }
    .onChange(of: phone.isOnScreen, initial: true) {
      guard phone.isOnScreen else { return }
      if hasAppeared, let page { Task { await page.refresh() } }
      hasAppeared = true
      Task { await SharedInbox.shared.look() }
      Task { await notices.tidyUp() }
    }
    .onChange(of: iconMenu.wantsMachines, initial: true) {
      if iconMenu.wantsMachines, !machines.isEmpty, sheet == nil { sheet = .machines }
      iconMenu.wantsMachines = false
    }
    .onChange(of: notices.wanted, initial: true) { openWanted() }
    // The first time the app comes on screen, and with each machine that is paired from then on.
    .task(id: phone.isOnScreen ? machines.map(\.id) : nil) {
      if phone.isOnScreen { await notices.arrange() }
    }
    // At the start too, because what an open page used can't be deleted until the app starts again.
    .onChange(of: machines.map(\.id), initial: true) { before, now in
      // The pairing screen is then the only one, and nothing is on top of it.
      if now.isEmpty { sheet = nil }
      if let new = now.first(where: { !before.contains($0) }) { chosen = new.text }
      Task { await storage.deleteAll(besides: now) }
    }
    .onChange(of: phone.pairing) { before, now in
      if before == .underway, now == .idle { sheet = nil }
      // A link can start a pairing from here too, and its result has to be seen. So does that of one whose
      // screen was swiped away.
      switch now {
      case .underway, .failed: if !machines.isEmpty { sheet = .pairing }
      case .idle, .asking: break
      }
    }
  }

  private func choose(_ machine: Machine) {
    chosen = machine.id.text
    sheet = nil
  }

  /// Opens the chat of a notification that was tapped. If its machine's page isn't there yet, that opens on
  /// the chat.
  private func openWanted() {
    guard let wanted = notices.wanted else { return }
    guard machines.contains(where: { $0.id == wanted.machine }) else { return notices.wanted = nil }
    chosen = wanted.machine.text
    sheet = nil
    guard let page, page.machine == wanted.machine else { return }
    notices.wanted = nil
    page.show(wanted.chat)
  }

  private func openPage() async {
    // SwiftUI starts this again after something covered the whole screen, such as the camera.
    if let page, page.machine == current?.id { return }
    page?.forgetRequests()
    page = nil
    notices.visible = nil
    guard hasAppeared, let current else { return }
    let page = MachinePage(current.id, on: phone, storage: storage)
    page.onMachines = { sheet = .machines }
    page.onChat = { notices.visible = $0.map { (current.id, $0) } }
    self.page = page
    openWanted()
    await page.open()
  }
}

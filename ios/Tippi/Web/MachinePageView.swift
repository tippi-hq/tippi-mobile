import SwiftUI

/// A machine's web UI on screen, or why there is none yet.
struct MachinePageView: View {
  let page: MachinePage
  let machine: Machine
  let onMachines: () -> Void

  var body: some View {
    switch page.state {
    case .open:
      // The page keeps clear of the edges itself, and makes room for the keyboard with the view.
      WebViewHost(page: page).ignoresSafeArea(.container)
        .overlay { if !page.hasDrawn { opening } }
    case .opening: opening
    case .unreachable:
      problem(
        "Can't reach \(machine.shownName)", image: "wifi.slash",
        detail: "Check that tippi is open there, and that both are online.")
    case .unanswered:
      problem(
        "No answer from \(machine.shownName)", image: "arrow.down.circle",
        detail: "Its tippi may be too old for this app. Update tippi there, then try again.")
    }
  }

  private func problem(_ title: String, image: String, detail: String) -> some View {
    ContentUnavailableView {
      Label(title, systemImage: image)
    } description: {
      Text(detail)
    } actions: {
      Button("Try again") { Task { await page.open() } }.buttonStyle(.borderedProminent)
      Button("Paired machines", action: onMachines)
    }
  }

  private var opening: some View {
    VStack(spacing: 24) {
      ProgressView("Connecting to \(machine.shownName)…")
      Button("Paired machines", action: onMachines)
    }
    .frame(maxWidth: .infinity, maxHeight: .infinity)
    .background(.panel)
  }
}

private struct WebViewHost: UIViewRepresentable {
  let page: MachinePage

  func makeUIView(context: Context) -> UIView { page.view }
  func updateUIView(_ view: UIView, context: Context) {}
}

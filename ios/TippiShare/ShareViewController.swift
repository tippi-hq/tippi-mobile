import SwiftUI
import UIKit

/// tippi in the share sheet: keeps what another app shared until tippi is opened, where the user picks a chat.
/// iOS gives an extension no way to open its app.
final class ShareViewController: UIViewController {
  private let progress = ShareProgress()
  private var keeping: Task<Void, Never>?

  override func viewDidLoad() {
    super.viewDidLoad()
    let content = UIHostingController(
      rootView: ShareView(progress: progress) { [weak self] in
        self?.keeping?.cancel()
        self?.extensionContext?.completeRequest(returningItems: nil)
      })
    addChild(content)
    content.view.frame = view.bounds
    content.view.autoresizingMask = [.flexibleWidth, .flexibleHeight]
    view.addSubview(content.view)
    content.didMove(toParent: self)
    keeping = Task { progress.state = await keep() ? .kept : .failed }
  }

  override func viewDidDisappear(_ animated: Bool) {
    super.viewDidDisappear(animated)
    // Swiped away before it said that it was added.
    keeping?.cancel()
  }

  private func keep() async -> Bool {
    let items = (extensionContext?.inputItems ?? []).compactMap { $0 as? NSExtensionItem }
    let shared = items.flatMap { $0.attachments ?? [] }
    guard let folder = SharedFolder() else { return false }
    return await folder.keep(shared, words: items.compactMap { $0.attributedContentText?.string })
  }
}

@MainActor
@Observable
final class ShareProgress {
  enum State { case keeping, kept, failed }
  var state = State.keeping
}

private struct ShareView: View {
  let progress: ShareProgress
  let onDone: () -> Void

  var body: some View {
    VStack(spacing: 16) {
      switch progress.state {
      case .keeping:
        ProgressView("Adding to tippi…")
        Button("Cancel", action: onDone)
      case .kept:
        ContentUnavailableView {
          Label("Added to tippi", systemImage: "checkmark.circle")
        } description: {
          Text("Open tippi to pick a chat for it. Nothing is sent until then.")
        } actions: {
          Button("Done", action: onDone).buttonStyle(.borderedProminent)
        }
      case .failed:
        ContentUnavailableView {
          Label("tippi can't take this", systemImage: "exclamationmark.triangle")
        } description: {
          Text("Save it to Files first, then attach it in tippi.")
        } actions: {
          Button("Close", action: onDone).buttonStyle(.borderedProminent)
        }
      }
    }
    .padding()
  }
}

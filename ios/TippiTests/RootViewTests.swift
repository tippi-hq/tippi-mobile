import SwiftUI
import Testing
import WebKit

@testable import Tippi

/// The whole app, with a pretend relay and machine.
@MainActor
@Suite(.timeLimit(.minutes(1)), .serialized) struct RootViewTests {
  private let bench: PhoneBench
  private let mac = FakeMachine()
  private let app: UIViewController

  init() async throws {
    bench = try PhoneBench()
    bench.serve(mac)
    mac.reply = {
      guard case .request(let id, _, let path, _, _) = $0 else { return [] }
      let html = Bytes("<title>page</title>".utf8)
      let file = WebUI.File(
        path: "/index.html", type: "text/html", size: html.count,
        sha256: Primitives.sha256(html).map { String(format: "%02x", $0) }.joined())
      let list = (try? JSONEncoder().encode(WebUI(policy: "", files: [file]))).map(Bytes.init) ?? []
      let content = path == SavedUI.listPath ? list : html
      return [.response(id: id, status: 200, headers: [:], .init(content: content))]
    }
    bench.phone.isOnScreen = true
    try await bench.pair(mac)
    let notices = Notices()
    notices.start(bench.phone, board: FakeBoard())
    app = UIHostingController(rootView: RootView(phone: bench.phone, iconMenu: IconMenu(), notices: notices))
    app.modalPresentationStyle = .fullScreen
    let scenes = UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }
    let root = try #require(scenes.first?.windows.first?.rootViewController)
    await present(app, on: root)
  }

  private func present(_ next: UIViewController, on controller: UIViewController) async {
    await withCheckedContinuation { done in
      controller.present(next, animated: false) { done.resume() }
    }
  }

  private func dismiss(_ controller: UIViewController) async {
    await withCheckedContinuation { done in controller.dismiss(animated: false) { done.resume() } }
  }

  private func webView(in view: UIView) -> WKWebView? {
    view as? WKWebView ?? view.subviews.lazy.compactMap { webView(in: $0) }.first
  }

  /// The camera and previews do that, and the user comes back to the chat they were in.
  @Test func thePageStaysWhenSomethingCoversTheScreen() async throws {
    await bench.until { webView(in: app.view)?.title == "page" }
    let page = try #require(webView(in: app.view))
    let cover = UIViewController()
    cover.modalPresentationStyle = .fullScreen
    await present(cover, on: app)
    try await Task.sleep(for: .milliseconds(300))
    await dismiss(app)
    try await Task.sleep(for: .milliseconds(500))
    #expect(webView(in: app.view) === page)
    await dismiss(app)
  }
}

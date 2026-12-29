import Observation
import WebKit

/// One machine's web UI, running in a web view. It reaches that machine and no other.
@MainActor
@Observable
final class MachinePage: NSObject {
  enum State: Equatable {
    case opening
    case open
    /// There is no copy yet, and the machine can't be reached.
    case unreachable
    /// There is no copy yet, and the machine gives none. An old tippi can pair, and knows of no more.
    case unanswered
  }

  static let scheme = "tippi-app"
  static let host = "app"
  static let address = URL(string: "\(scheme)://\(host)/")!  // A constant that is a valid address.
  private static let bridge = "tippiPhone"
  /// The same as on Android.
  private static let sayWhenDrawn = """
    new PerformanceObserver((list, observer) => {
      if (!list.getEntriesByName('first-contentful-paint').length) return;
      observer.disconnect();
      window.\(bridge).postMessage('{"type":"drawn"}');
    }).observe({ type: 'paint', buffered: true });
    """

  private(set) var state = State.opening
  /// Whether the open page shows anything yet. The first time, its files still have to come from the machine.
  private(set) var hasDrawn = false
  @ObservationIgnored let view: WKWebView
  @ObservationIgnored var onMachines: () -> Void = {}
  /// Called with the ID of the chat on screen, or nil on any other of the page's screens.
  @ObservationIgnored var onChat: (String?) -> Void = { _ in }
  @ObservationIgnored let machine: DeviceID
  @ObservationIgnored private let phone: Phone
  @ObservationIgnored private let notices: Notices
  @ObservationIgnored private let saved: SavedUI
  @ObservationIgnored private let loads: PageLoads
  @ObservationIgnored private let files: PageFiles
  @ObservationIgnored private var version: WebUI?
  @ObservationIgnored private var isUpdating = false
  @ObservationIgnored private var drawing: Task<Void, Never>?
  /// Counts from when the page's files are there. A blank page is better than none, should the web view never
  /// say that it drew something.
  @ObservationIgnored private let drawingLimit: Duration
  /// Where the page opens.
  @ObservationIgnored private var start = MachinePage.address
  @ObservationIgnored private var addressWatch: NSKeyValueObservation?
  /// The page's own requests over the bridge: its IDs, and those on the link.
  @ObservationIgnored private var requests: [String: String] = [:]
  /// The files on their way to the phone's own apps.
  @ObservationIgnored private var errands: [UUID: Task<Void, Never>] = [:]

  init(
    _ machine: DeviceID, on phone: Phone, storage: WebStorage, notices: Notices = .shared,
    picked: PickedFiles = .shared, inbox: SharedInbox = .shared, screen: (any FileScreen)? = nil,
    drawingLimit: Duration = .seconds(15), patience: Duration = .seconds(45)
  ) {
    self.machine = machine
    self.phone = phone
    self.notices = notices
    self.drawingLimit = drawingLimit
    saved = SavedUI(in: storage.folder(for: machine)) { [weak phone] path in
      try await phone?.download(path, from: machine, patience: patience) ?? { throw LinkError.closed }()
    }
    loads = PageLoads(from: machine, on: phone, saved: saved, picked: picked)
    let configuration = WKWebViewConfiguration()
    configuration.websiteDataStore = storage.websiteData(for: machine)
    configuration.allowsInlineMediaPlayback = true
    configuration.setURLSchemeHandler(loads, forURLScheme: Self.scheme)
    let handler = WeakHandler()
    configuration.userContentController.add(handler, name: Self.bridge)
    // The same shape as Android's own bridge object, so the page needs to know only one.
    configuration.userContentController.addUserScript(
      WKUserScript(
        source: """
          window.\(Self.bridge) = {
            onmessage: null,
            postMessage: (text) => window.webkit.messageHandlers.\(Self.bridge).postMessage(text),
          };
          \(Self.sayWhenDrawn)
          """, injectionTime: .atDocumentStart, forMainFrameOnly: true))
    view = WKWebView(frame: .zero, configuration: configuration)
    files = PageFiles(
      of: machine, on: phone, screen: screen ?? SystemFileScreen(on: view), files: picked, inbox: inbox)
    super.init()
    handler.page = self
    // Nothing in the app leads away from a page that is empty, or that lacks a part.
    loads.onMissingPart = { [weak self] in if let self, view.isLoading { state = .unreachable } }
    inbox.onChange = { [weak self] in self?.tell(SharedNews()) }
    view.navigationDelegate = self
    view.uiDelegate = self
    view.scrollView.contentInsetAdjustmentBehavior = .never
    view.scrollView.delegate = self
    // Each screen of the page is a step in its history, so the swipe goes back from one.
    view.allowsBackForwardNavigationGestures = true
    view.isOpaque = false
    addressWatch = view.observe(\.url) { [weak self] view, _ in
      MainActor.assumeIsolated {
        let path = view.url?.pathComponents ?? []
        self?.onChat(path.count == 3 && path[1] == "chat" ? path[2] : nil)
      }
    }
    #if DEBUG
      view.isInspectable = true
    #endif
  }

  /// Opens the page, from the saved copy if there is one. Then looks for a newer version.
  func open() async {
    state = .opening
    do {
      version = try await saved.open()
      loads.version = version
    } catch LinkError.timeout, LinkError.refused {
      state = .unanswered
      return
    } catch {
      state = .unreachable
      return
    }
    hasDrawn = false
    view.load(URLRequest(url: start))
    drawing?.cancel()
    drawing = Task { [weak self, drawingLimit] in
      while self?.view.isLoading == true, (try? await Task.sleep(for: .milliseconds(100))) != nil {}
      try? await Task.sleep(for: drawingLimit)
      if !Task.isCancelled { self?.hasDrawn = true }
    }
    start = Self.address
    state = .open
    await update()
  }

  /// Shows a chat, now or as soon as the page opens. It only goes there, as following a link would.
  func show(_ chat: ChatPlace) {
    guard let address = URL(string: chat.path, relativeTo: Self.address)?.absoluteURL else { return }
    if state == .open { view.load(URLRequest(url: address)) } else { start = address }
  }

  /// Tries again, or looks for a newer version, when the app is back on screen.
  func refresh() async {
    switch state {
    case .opening: break
    case .open: await update()
    case .unreachable, .unanswered: await open()
    }
  }

  private func update() async {
    guard !isUpdating else { return }
    isUpdating = true
    // The relay carries only so many messages a second, and the page needs its own files first.
    while view.isLoading, (try? await Task.sleep(for: .milliseconds(100))) != nil {}
    // Without the machine, the copy does until the next time.
    try? await saved.update()
    isUpdating = false
  }

  /// Ends whatever the page still waits for.
  func forgetRequests() {
    for id in requests.values { phone.cancel(id) }
    requests = [:]
    for errand in errands.values { errand.cancel() }
    errands = [:]
  }

  // MARK: The bridge

  fileprivate func receive(_ message: WKScriptMessage) {
    // A frame can post messages too, and may be a page that an agent wrote.
    let origin = message.frameInfo.securityOrigin
    guard message.frameInfo.isMainFrame, origin.protocol == Self.scheme, origin.host == Self.host,
      let text = message.body as? String
    else { return }
    receive(text)
  }

  func receive(_ text: String) {
    switch PageMessage(text) {
    case .request(let id, let request):
      guard requests[id] == nil else { return }
      requests[id] = phone.ask(request, of: machine) { [weak self] answer in
        guard let self else { return }
        if answer == .ended || answer == .lost { requests[id] = nil }
        tell(PageAnswer(answer, to: id))
      }
    case .cancel(let id):
      if let request = requests.removeValue(forKey: id) { phone.cancel(request) }
    case .refused(let id, let status): tell(PageAnswer(refusing: id, status: status))
    case .machines: onMachines()
    case .drawn:
      drawing?.cancel()
      hasDrawn = true
    case .notifications(let id, let ask): Task { await answer(ask, id: id) }
    case .pick(let id, let source, let original):
      Task { tell(PickedAnswer(id: id, files: await files.pick(from: source, original: original))) }
    case .shared(let id):
      let shared = files.shared()
      tell(
        SharedAnswer(
          id: id, shares: shared.shares, waiting: shared.isWaiting, files: shared.files, text: shared.text))
    case .taken(let shares): files.drop(shares)
    case .file(let id, let ask, let path, let name):
      let errand = UUID()
      errands[errand] = Task {
        let status = await files.hand(path, named: name, to: ask)
        errands[errand] = nil
        if !Task.isCancelled { tell(FileAnswer(id: id, status: status)) }
      }
    case nil: break
    }
  }

  private func answer(_ ask: PageMessage.AboutNotifications, id: String) async {
    if ask == .settings { notices.openSettings() }
    let permission = await ask == .request ? notices.request() : notices.permission()
    tell(NotificationsAnswer(id: id, ask: ask, permission: permission))
  }

  private func tell(_ answer: some Encodable) {
    guard let data = try? JSONEncoder().encode(answer) else { return }
    view.callAsyncJavaScript(
      "window.\(Self.bridge).onmessage?.({ data })",
      arguments: ["data": String(decoding: data, as: UTF8.self)], in: nil, in: .page)
  }
}

extension MachinePage: WKNavigationDelegate, WKUIDelegate {
  func webView(
    _ webView: WKWebView, decidePolicyFor action: WKNavigationAction
  ) async -> WKNavigationActionPolicy {
    guard let url = action.request.url else { return .cancel }
    let isPage = url.scheme == Self.scheme && url.host() == Self.host
    guard action.targetFrame?.isMainFrame ?? true else {
      // Frames show previews, and never a website.
      return isPage || ["about", "blob", "data"].contains(url.scheme) ? .allow : .cancel
    }
    if isPage {
      // A link to anything else would leave an error where the page was.
      return version?.file(at: url.path(percentEncoded: false)) == nil || url.path().hasPrefix("/v1/")
        ? .cancel : .allow
    }
    // The page's links open in the browser. A frame can't follow one here.
    if action.navigationType == .linkActivated { openOutside(url) }
    return .cancel
  }

  func webView(_ webView: WKWebView, didStartProvisionalNavigation navigation: WKNavigation!) {
    forgetRequests()
  }

  func webViewWebContentProcessDidTerminate(_ webView: WKWebView) { webView.reload() }

  func webView(
    _ webView: WKWebView, createWebViewWith configuration: WKWebViewConfiguration,
    for action: WKNavigationAction, windowFeatures: WKWindowFeatures
  ) -> WKWebView? {
    // Frames have no business opening anything.
    if action.sourceFrame.isMainFrame, let url = action.request.url { openOutside(url) }
    return nil
  }

  private func openOutside(_ url: URL) {
    guard ["https", "http", "mailto"].contains(url.scheme) else { return }
    UIApplication.shared.open(url)
  }
}

extension MachinePage: UIScrollViewDelegate {
  /// The page scrolls inside itself, and the view makes room for the keyboard. WebKit scrolls the whole
  /// page for it as well, and then takes taps in the wrong place.
  func scrollViewDidScroll(_ scrollView: UIScrollView) {
    if scrollView.contentOffset != .zero { scrollView.contentOffset = .zero }
  }
}

/// WebKit keeps its handler as long as the web view, which the page owns: without this, neither would go.
@MainActor
private final class WeakHandler: NSObject, WKScriptMessageHandler {
  weak var page: MachinePage?

  func userContentController(
    _ controller: WKUserContentController, didReceive message: WKScriptMessage
  ) { page?.receive(message) }
}
